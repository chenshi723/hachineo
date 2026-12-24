import test from "node:test";
import assert from "node:assert/strict";
import { EventEmitter } from "node:events";
import http from "node:http";
import {
  clearResponsesFallbackCache,
  closeCodexIngress,
  codexIngressFor,
  createCodexProxyServer,
  drainCodexIngress,
  ensureCodexIngress,
} from "../gw/codex-proxy.mjs";
import { waitForDrain } from "../gw/codex-proxy-transport.mjs";

function listenServer(handler) {
  return new Promise((resolve, reject) => {
    const srv = http.createServer(handler);
    srv.once("error", reject);
    srv.listen(0, "127.0.0.1", () => {
      const { port } = srv.address();
      resolve({
        server: srv,
        port,
        baseUrl: `http://127.0.0.1:${port}/v1`,
        close: () => new Promise((r) => {
          try { srv.closeAllConnections?.(); } catch { /* 清理测试连接忽略异常 */ }
          srv.close(() => r());
        }),
      });
    });
  });
}

function readJsonBody(req) {
  return new Promise((resolve, reject) => {
    const chunks = [];
    req.on("data", (c) => chunks.push(c));
    req.on("end", () => {
      try { resolve(JSON.parse(Buffer.concat(chunks).toString("utf8"))); }
      catch (e) { reject(e); }
    });
    req.on("error", reject);
  });
}

function parseSseFrames(raw) {
  return raw.split(/\r?\n\r?\n/).filter(Boolean).map((block) => {
    let event = "";
    const dataLines = [];
    for (const line of block.split(/\r?\n/)) {
      if (line.startsWith("event:")) event = line.slice(6).trim();
      else if (line.startsWith("data:")) dataLines.push(line.slice(5).trim());
    }
    const rawData = dataLines.join("\n");
    let data = rawData;
    try { data = JSON.parse(rawData); } catch { /* 非 JSON 数据保留原文 */ }
    return { event, data };
  });
}

function makeDeferred() {
  let resolve, reject;
  const promise = new Promise((res, rej) => { resolve = res; reject = rej; });
  return { promise, resolve, reject };
}

function httpPostRaw(port, path, token, payload) {
  return new Promise((resolve, reject) => {
    const body = Buffer.from(JSON.stringify(payload), "utf8");
    const req = http.request({
      host: "127.0.0.1",
      port,
      path,
      method: "POST",
      headers: {
        host: `127.0.0.1:${port}`,
        authorization: `Bearer ${token}`,
        "content-type": "application/json",
        "content-length": body.length,
      },
    }, (res) => {
      const chunks = [];
      res.on("data", (c) => chunks.push(c));
      res.on("end", () => resolve({ status: res.statusCode, headers: res.headers, text: Buffer.concat(chunks).toString("utf8") }));
      res.on("error", reject);
    });
    req.on("error", reject);
    req.end(body);
  });
}

test("M-07 并发多模型复用同一端口：Session 1 流式 deepseek-reasoner 期间 Session 2 切 deepseek-chat 绝不中断", async () => {
  const firstChunkSent = makeDeferred();
  const releaseReasoner = makeDeferred();
  const seenModels = [];

  const up = await listenServer(async (req, res) => {
    const body = await readJsonBody(req);
    seenModels.push(body.model);
    res.writeHead(200, { "content-type": "text/event-stream; charset=utf-8" });
    if (body.model === "deepseek-reasoner") {
      res.write(`data: ${JSON.stringify({ id: "c1", choices: [{ index: 0, delta: { reasoning_content: "step-1" } }] })}\n\n`);
      firstChunkSent.resolve();
      await releaseReasoner.promise;
      res.write(`data: ${JSON.stringify({ id: "c1", choices: [{ index: 0, delta: { content: "reasoner-final" }, finish_reason: "stop" }] })}\n\n`);
      res.write("data: [DONE]\n\n");
      res.end();
      return;
    }
    res.write(`data: ${JSON.stringify({ id: "c2", choices: [{ index: 0, delta: { content: "chat-fast-reply" }, finish_reason: "stop" }] })}\n\n`);
    res.write("data: [DONE]\n\n");
    res.end();
  });

  const providerId = "deepseek-live-shared";
  try {
    const ing1 = await ensureCodexIngress({
      id: providerId,
      baseUrl: up.baseUrl,
      apiKey: "sk-deepseek-live",
      wireApi: "chat",
      model: "deepseek-reasoner",
      allowLoopback: true,
    });

    // Session 1 启动 deepseek-reasoner 流式请求并在中途暂停
    const s1Started = makeDeferred();
    const s1Promise = new Promise((resolve, reject) => {
      const body = Buffer.from(JSON.stringify({ model: "deepseek-reasoner", input: "think hard", stream: true }), "utf8");
      const req = http.request({
        host: "127.0.0.1",
        port: ing1.port,
        path: "/v1/responses",
        method: "POST",
        headers: {
          host: `127.0.0.1:${ing1.port}`,
          authorization: ing1.authHeader,
          "content-type": "application/json",
          "content-length": body.length,
        },
      }, (res) => {
        const chunks = [];
        res.on("data", (c) => {
          chunks.push(c);
          s1Started.resolve();
        });
        res.on("end", () => resolve({ status: res.statusCode, text: Buffer.concat(chunks).toString("utf8") }));
        res.on("error", reject);
      });
      req.on("error", reject);
      req.end(body);
    });

    await firstChunkSent.promise;
    await s1Started.promise;

    // Session 2 并发以另一模型 deepseek-chat 获取同一厂商入口
    const ing2 = await ensureCodexIngress({
      id: providerId,
      baseUrl: up.baseUrl,
      apiKey: "sk-deepseek-live",
      wireApi: "chat",
      model: "deepseek-chat",
      allowLoopback: true,
    });
    assert.strictEqual(ing2, ing1, "同厂商切换模型必须复用同一代理实例与端口");
    assert.equal(ing2.port, ing1.port);
    assert.ok(ing1.models.includes("deepseek-reasoner") && ing1.models.includes("deepseek-chat"));

    // Session 2 在共享端口上并发完成 deepseek-chat 请求
    const s2 = await httpPostRaw(ing2.port, "/v1/responses", ing2.token, {
      model: "deepseek-chat",
      input: "quick answer",
      stream: true,
    });
    assert.equal(s2.status, 200);
    const s2Completed = parseSseFrames(s2.text).find((f) => f.event === "response.completed");
    assert.equal(s2Completed?.data?.response?.output?.[0]?.content?.[0]?.text, "chat-fast-reply");

    // 放行 Session 1：必须完整收尾，无 ECONNREFUSED 或截断
    releaseReasoner.resolve();
    const s1 = await s1Promise;
    assert.equal(s1.status, 200);
    const s1Frames = parseSseFrames(s1.text);
    const s1Completed = s1Frames.find((f) => f.event === "response.completed");
    assert.ok(s1Completed, "Session 1 必须收到 response.completed");
    assert.equal(s1Completed.data.response.output[0].type, "reasoning");
    assert.equal(s1Completed.data.response.output[0].summary[0].text, "step-1");
    assert.equal(s1Completed.data.response.output[1].content[0].text, "reasoner-final");
    assert.deepEqual(seenModels.sort(), ["deepseek-chat", "deepseek-reasoner"]);
  } finally {
    await closeCodexIngress(providerId, { immediate: true });
    await up.close();
  }
});

test("M-07 配置真实变更代际优雅排空：旧流完整结束后旧端口才关闭，新流量走新端口，支持 drainCodexIngress", async () => {
  const s1FirstChunk = makeDeferred();
  const s1Release = makeDeferred();
  const seenAuth = [];

  const up = await listenServer(async (req, res) => {
    const body = await readJsonBody(req);
    const auth = req.headers.authorization || "";
    seenAuth.push(auth);
    res.writeHead(200, { "content-type": "text/event-stream; charset=utf-8" });
    if (body.messages?.[0]?.content === "hold-stream") {
      res.write(`data: ${JSON.stringify({ id: "hold", choices: [{ index: 0, delta: { content: "part-a-" } }] })}\n\n`);
      s1FirstChunk.resolve();
      await s1Release.promise;
      res.write(`data: ${JSON.stringify({ id: "hold", choices: [{ index: 0, delta: { content: "part-b" }, finish_reason: "stop" }] })}\n\n`);
      res.write("data: [DONE]\n\n");
      res.end();
      return;
    }
    res.write(`data: ${JSON.stringify({ id: "fast", choices: [{ index: 0, delta: { content: `ok:${auth}` }, finish_reason: "stop" }] })}\n\n`);
    res.write("data: [DONE]\n\n");
    res.end();
  });

  const providerId = "deepseek-rotate-drain";
  try {
    const oldIng = await ensureCodexIngress({
      id: providerId,
      baseUrl: up.baseUrl,
      apiKey: "sk-key-v1",
      wireApi: "chat",
      model: "deepseek-chat",
      allowLoopback: true,
    });

    const gotFirstByte = makeDeferred();
    const s1Promise = new Promise((resolve, reject) => {
      const body = Buffer.from(JSON.stringify({ model: "deepseek-chat", input: "hold-stream", stream: true }), "utf8");
      const req = http.request({
        host: "127.0.0.1",
        port: oldIng.port,
        path: "/v1/responses",
        method: "POST",
        headers: {
          host: `127.0.0.1:${oldIng.port}`,
          authorization: oldIng.authHeader,
          "content-type": "application/json",
          "content-length": body.length,
        },
      }, (res) => {
        const chunks = [];
        res.on("data", (c) => { chunks.push(c); gotFirstByte.resolve(); });
        res.on("end", () => resolve({ status: res.statusCode, text: Buffer.concat(chunks).toString("utf8") }));
        res.on("error", reject);
      });
      req.on("error", reject);
      req.end(body);
    });

    await s1FirstChunk.promise;
    await gotFirstByte.promise;

    // 变更 apiKey -> 必须创建新代际，同时旧代际进入 draining 但绝不立即关闭
    const newIng = await ensureCodexIngress({
      id: providerId,
      baseUrl: up.baseUrl,
      apiKey: "sk-key-v2",
      wireApi: "chat",
      model: "deepseek-chat",
      allowLoopback: true,
    });
    assert.notEqual(newIng.port, oldIng.port);
    assert.strictEqual(codexIngressFor(providerId), newIng);
    assert.equal(oldIng.stats().draining, true);
    assert.equal(oldIng.stats().closed, false, "旧代际有在途流时不得提前关闭");
    assert.equal(oldIng.stats().activeRequests, 1);

    // 直接打向正在排空的旧端口的新请求返回 503
    const rej = await httpPostRaw(oldIng.port, "/v1/responses", oldIng.token, { model: "deepseek-chat", input: "late" });
    assert.equal(rej.status, 503);

    // 新代际立即使用新 apiKey 服务
    const rNew = await httpPostRaw(newIng.port, "/v1/responses", newIng.token, { model: "deepseek-chat", input: "fast", stream: true });
    assert.equal(rNew.status, 200);
    const newDone = parseSseFrames(rNew.text).find((f) => f.event === "response.completed");
    assert.equal(newDone?.data?.response?.output?.[0]?.content?.[0]?.text, "ok:Bearer sk-key-v2");

    // 放行旧代际上的在途流 -> 完整读完后旧代际自动关闭
    s1Release.resolve();
    const s1 = await s1Promise;
    assert.equal(s1.status, 200);
    const s1Done = parseSseFrames(s1.text).find((f) => f.event === "response.completed");
    assert.equal(s1Done?.data?.response?.output?.[0]?.content?.[0]?.text, "part-a-part-b");

    await oldIng.drain();
    assert.equal(oldIng.stats().closed, true);
    assert.equal(oldIng.stats().activeRequests, 0);

    // 显式调用 drainCodexIngress 排空新代际
    const drained = await drainCodexIngress(providerId);
    assert.equal(drained, 1);
    assert.equal(newIng.stats().closed, true);
    assert.equal(codexIngressFor(providerId), null);
  } finally {
    await closeCodexIngress(providerId, { immediate: true });
    await up.close();
  }
});

test("M-07 并发冷启单飞合并：多路并发 ensureCodexIngress 只建 1 个监听端口", async () => {
  const up = await listenServer((_req, res) => { res.writeHead(200); res.end("{}"); });
  const providerId = "singleflight-cold-start";
  try {
    const [a, b, c] = await Promise.all([
      ensureCodexIngress({ id: providerId, baseUrl: up.baseUrl, apiKey: "sk-sf", wireApi: "chat", model: "deepseek-reasoner", allowLoopback: true }),
      ensureCodexIngress({ id: providerId, baseUrl: up.baseUrl, apiKey: "sk-sf", wireApi: "chat", model: "deepseek-chat", allowLoopback: true }),
      ensureCodexIngress({ id: providerId, baseUrl: up.baseUrl, apiKey: "sk-sf", wireApi: "chat", model: "deepseek-v3.2", allowLoopback: true }),
    ]);
    assert.strictEqual(a, b);
    assert.strictEqual(b, c);
    assert.ok(a.models.includes("deepseek-reasoner"));
    assert.ok(a.models.includes("deepseek-chat"));
    assert.ok(a.models.includes("deepseek-v3.2"));
  } finally {
    await closeCodexIngress(providerId, { immediate: true });
    await up.close();
  }
});

test("M-09 POST /v1/responses/compact 与 /responses/compact：Responses 直通、404 降级 Chat、本地确定性兜底与 SSRF 拦截", async () => {
  let mode = "native";
  const hits = [];
  const up = await listenServer(async (req, res) => {
    const body = await readJsonBody(req);
    hits.push({ path: req.url, body });
    if (req.url === "/v1/responses/compact") {
      if (mode === "native") {
        res.writeHead(200, { "content-type": "application/json" });
        res.end(JSON.stringify({
          id: "cmp_native_1",
          object: "response.compaction",
          output: [{ id: "msg_nat", type: "message", role: "assistant", status: "completed", content: [{ type: "output_text", text: "native-compact-ok" }] }],
        }));
        return;
      }
      res.writeHead(404, { "content-type": "application/json" });
      res.end(JSON.stringify({ error: { message: "Not found: /v1/responses/compact" } }));
      return;
    }
    if (req.url === "/v1/chat/completions") {
      if (mode === "chat_fail") {
        res.writeHead(500, { "content-type": "application/json" });
        res.end(JSON.stringify({ error: { message: "upstream boom" } }));
        return;
      }
      res.writeHead(200, { "content-type": "application/json" });
      res.end(JSON.stringify({
        id: "chat_cmp_1",
        choices: [{ index: 0, message: { role: "assistant", content: "chat-summarized-history" }, finish_reason: "stop" }],
        usage: { prompt_tokens: 100, completion_tokens: 20, total_tokens: 120 },
      }));
      return;
    }
    res.writeHead(404); res.end();
  });

  const sampleInput = [
    { type: "message", role: "user", content: [{ type: "input_text", text: "Fix login timeout bug" }] },
    { type: "function_call", call_id: "c1", name: "exec_command", arguments: "{\"cmd\":\"npm test\"}" },
    { type: "function_call_output", call_id: "c1", output: [{ type: "input_image", image_url: `data:image/png;base64,${"A".repeat(400)}` }] },
  ];

  const respProxy = await createCodexProxyServer({
    baseUrl: up.baseUrl, apiKey: "sk-cmp", wireApi: "responses", model: "gpt-5.4", allowLoopback: true, registerGlobal: false,
  });
  const chatProxy = await createCodexProxyServer({
    baseUrl: up.baseUrl, apiKey: "sk-cmp", wireApi: "chat", model: "deepseek-chat", allowLoopback: true, registerGlobal: false,
  });
  const ssrfProxy = await createCodexProxyServer({
    baseUrl: "http://10.10.10.10/v1", apiKey: "sk-ssrf", wireApi: "chat", model: "deepseek-chat", allowLoopback: false, registerGlobal: false,
  });

  try {
    // 1) Responses 原生 /v1/responses/compact & /responses/compact 直通 200
    clearResponsesFallbackCache();
    const rNative = await httpPostRaw(respProxy.port, "/v1/responses/compact", respProxy.token, { model: "gpt-5.4", input: sampleInput });
    assert.equal(rNative.status, 200);
    assert.equal(JSON.parse(rNative.text).output[0].content[0].text, "native-compact-ok");

    const rAlias = await httpPostRaw(respProxy.port, "/responses/compact", respProxy.token, { model: "gpt-5.4", input: sampleInput });
    assert.equal(rAlias.status, 200);
    assert.equal(JSON.parse(rAlias.text).id, "cmp_native_1");

    // 2) 上游 /v1/responses/compact 返回 404 时，优雅降级 Chat Completions 摘要
    mode = "404_fallback";
    const rFallback = await httpPostRaw(respProxy.port, "/v1/responses/compact", respProxy.token, { model: "gpt-5.4", input: sampleInput });
    assert.equal(rFallback.status, 200);
    const fbJson = JSON.parse(rFallback.text);
    assert.equal(fbJson.object, "response.compaction");
    assert.equal(fbJson.output[0].content[0].text, "chat-summarized-history");
    assert.equal(fbJson.usage.total_tokens, 120);

    // 3) Chat 协议压缩：脱敏图片 base64，调用 /v1/chat/completions
    hits.length = 0;
    const rChat = await httpPostRaw(chatProxy.port, "/v1/responses/compact", chatProxy.token, { model: "deepseek-chat", input: sampleInput });
    assert.equal(rChat.status, 200);
    assert.equal(JSON.parse(rChat.text).object, "response.compaction");
    const sentPrompt = hits[0]?.body?.messages?.[1]?.content || "";
    assert.ok(sentPrompt.includes("[image omitted: image/png"), "压缩转录不得带入原始 base64 图片");
    assert.ok(!sentPrompt.includes("A".repeat(100)));

    // 4) Stage 3B [19]: Chat 上游 500 默认必须显式失败（不伪造 HTTP 200）；空输入返回 400；仅显式 allowLocalCompactFallback 才启用本地兜底
    mode = "chat_fail";
    const rFail = await httpPostRaw(chatProxy.port, "/v1/responses/compact", chatProxy.token, { model: "deepseek-chat", input: sampleInput });
    assert.equal(rFail.status, 500, "上游 Chat 压缩失败默认不得伪造 HTTP 200");

    const rEmpty = await httpPostRaw(chatProxy.port, "/v1/responses/compact", chatProxy.token, { model: "deepseek-chat", input: [] });
    assert.equal(rEmpty.status, 400, "空输入压缩不得伪造 HTTP 200");

    const optInProxy = await createCodexProxyServer({
      baseUrl: up.baseUrl, apiKey: "sk-cmp", wireApi: "chat", model: "deepseek-chat", allowLoopback: true, allowLocalCompactFallback: true, registerGlobal: false,
    });
    try {
      const rLocal = await httpPostRaw(optInProxy.port, "/v1/responses/compact", optInProxy.token, { model: "deepseek-chat", input: sampleInput });
      assert.equal(rLocal.status, 200);
      const localJson = JSON.parse(rLocal.text);
      assert.equal(localJson.object, "response.compaction");
      assert.ok(localJson.output[0].content[0].text.includes("Fix login timeout bug"));
    } finally {
      await optInProxy.close();
    }

    // 5) SSRF 防护在 /v1/responses/compact 依然严格生效
    const rSsrf = await httpPostRaw(ssrfProxy.port, "/v1/responses/compact", ssrfProxy.token, { model: "deepseek-chat", input: sampleInput });
    assert.equal(rSsrf.status, 403);
    assert.equal(JSON.parse(rSsrf.text).error.code, "ssrf_blocked");
  } finally {
    await Promise.all([respProxy.close(), chatProxy.close(), ssrfProxy.close(), up.close()]);
  }
});

test("M-09 背压 waitForDrain 断连槽位死锁回归：慢客户端触发背压后强断 socket，并发槽位立即释放绝不 429", async () => {
  let upstreamAborted = false;
  const up = await listenServer(async (req, res) => {
    const body = await readJsonBody(req);
    if (body.input === "probe") {
      res.writeHead(200, { "content-type": "application/json" });
      res.end(JSON.stringify({ id: "resp_probe", object: "response", status: "completed", output: [] }));
      return;
    }
    res.writeHead(200, { "content-type": "text/event-stream; charset=utf-8" });
    const bigChunk = `data: ${"X".repeat(256 * 1024)}\n\n`;
    let stopped = false;
    res.on("close", () => {
      stopped = true;
      if (!res.writableFinished) upstreamAborted = true;
    });
    const pump = () => {
      if (stopped || res.destroyed) return;
      for (let i = 0; i < 8; i++) {
        if (stopped || res.destroyed) return;
        if (!res.write(bigChunk)) {
          res.once("drain", pump);
          return;
        }
      }
      setImmediate(pump);
    };
    pump();
  });

  const proxy = await createCodexProxyServer({
    baseUrl: up.baseUrl,
    apiKey: "sk-bp",
    wireApi: "responses",
    model: "gpt-5.4",
    maxConcurrency: 1,
    maxQueue: 0,
    allowLoopback: true,
    registerGlobal: false,
  });

  try {
    const gotHeaders = makeDeferred();
    const payload = Buffer.from(JSON.stringify({ model: "gpt-5.4", input: "flood", stream: true }), "utf8");
    const req1 = http.request({
      host: "127.0.0.1",
      port: proxy.port,
      path: "/v1/responses",
      method: "POST",
      headers: {
        host: `127.0.0.1:${proxy.port}`,
        authorization: proxy.authHeader,
        "content-type": "application/json",
        "content-length": payload.length,
      },
    }, (res) => {
      res.pause(); // 停止消费，迅速顶满内核发送缓冲区触发服务端 waitForDrain
      gotHeaders.resolve();
    });
    req1.on("error", () => { /* 主动销毁客户端连接会触发 ECONNRESET，属预期 */ });
    req1.end(payload);

    await gotHeaders.promise;
    await new Promise((r) => setTimeout(r, 80));
    assert.equal(proxy.stats().limiter.active, 1, "客户端暂停读取时应占住唯一并发槽位");

    // 客户端在服务端等待 drain 时直接硬断 TCP 连接
    req1.destroy();

    const deadline = Date.now() + 1500;
    while (proxy.stats().limiter.active > 0 && Date.now() < deadline) {
      await new Promise((r) => setTimeout(r, 20));
    }
    assert.equal(proxy.stats().limiter.active, 0, "客户端断连后并发槽位必须立即释放");

    // 紧接着发起探测请求：必须 200（绝不能 429 死锁）
    const probe = await httpPostRaw(proxy.port, "/v1/responses", proxy.token, { model: "gpt-5.4", input: "probe", stream: false });
    assert.equal(probe.status, 200);
    assert.equal(JSON.parse(probe.text).id, "resp_probe");
    const abortDeadline = Date.now() + 500;
    while (!upstreamAborted && Date.now() < abortDeadline) {
      await new Promise((r) => setTimeout(r, 10));
    }
    assert.equal(upstreamAborted, true, "上游流必须同步中止");

    // 单元测试 waitForDrain：验证 drain / close / error / abort 竞态返回及全量监听器清理
    for (const [ev, expected] of [["drain", true], ["close", false], ["error", false], ["abort", false]]) {
      const fakeRes = new EventEmitter();
      const ac = new AbortController();
      const p = waitForDrain(fakeRes, ac.signal);
      if (ev === "abort") ac.abort();
      else fakeRes.emit(ev);
      assert.equal(await p, expected);
      assert.equal(fakeRes.listenerCount("drain"), 0);
      assert.equal(fakeRes.listenerCount("close"), 0);
      assert.equal(fakeRes.listenerCount("error"), 0);
      assert.equal(fakeRes.listenerCount("finish"), 0);
    }
  } finally {
    await proxy.close();
    await up.close();
  }
});

test("M-10 Responses 直通 400 reasoning.effort 剥离重试 + 404 回退缓存 TTL 到期自动恢复", async () => {
  let responsesReady = false;
  const seenResponsesBodies = [];
  let chatCount = 0;

  const up = await listenServer(async (req, res) => {
    const body = await readJsonBody(req);
    if (req.url === "/v1/responses") {
      seenResponsesBodies.push(body);
      if (!responsesReady) {
        res.writeHead(404, { "content-type": "application/json" });
        res.end(JSON.stringify({ error: { message: "route /v1/responses not implemented" } }));
        return;
      }
      if (body.reasoning !== undefined) {
        res.writeHead(400, { "content-type": "application/json" });
        res.end(JSON.stringify({ error: { message: "Unknown parameter: 'reasoning.effort' is not supported" } }));
        return;
      }
      res.writeHead(200, { "content-type": "application/json" });
      res.end(JSON.stringify({ id: "resp_direct_ok", object: "response", status: "completed", output: [] }));
      return;
    }
    if (req.url === "/v1/chat/completions") {
      chatCount++;
      res.writeHead(200, { "content-type": "application/json" });
      res.end(JSON.stringify({
        id: "chat_fb",
        choices: [{ index: 0, message: { role: "assistant", content: "from-chat-fallback" }, finish_reason: "stop" }],
      }));
      return;
    }
    res.writeHead(404); res.end();
  });

  clearResponsesFallbackCache();
  const proxy = await createCodexProxyServer({
    baseUrl: up.baseUrl,
    apiKey: "sk-ttl",
    wireApi: "responses",
    model: "relay-model",
    fallbackToChatOn404: true,
    fallbackTtlMs: 120,
    allowLoopback: true,
    registerGlobal: false,
  });

  try {
    // 1) 上游 /v1/responses 暂返回 404 -> 自动降级 chat 并写入 TTL 缓存
    const r1 = await httpPostRaw(proxy.port, "/v1/responses", proxy.token, { model: "relay-model", input: "hello", stream: false });
    assert.equal(r1.status, 200);
    assert.equal(JSON.parse(r1.text).output[0].content[0].text, "from-chat-fallback");
    assert.equal(seenResponsesBodies.length, 1);
    assert.equal(chatCount, 1);

    // 2) TTL 内再次请求直接命中 chat 回退缓存，不重复打 /v1/responses
    const r2 = await httpPostRaw(proxy.port, "/v1/responses", proxy.token, { model: "relay-model", input: "hello2", stream: false });
    assert.equal(r2.status, 200);
    assert.equal(seenResponsesBodies.length, 1);
    assert.equal(chatCount, 2);

    // 3) 上游恢复支持 /v1/responses，等待 TTL (120ms) 过期后自动重新探测，并触发 400 reasoning.effort 剥离重试！
    responsesReady = true;
    await new Promise((r) => setTimeout(r, 170));

    const r3 = await httpPostRaw(proxy.port, "/v1/responses", proxy.token, {
      model: "relay-model",
      input: "hello3",
      reasoning: { effort: "high" },
      stream: false,
    });
    assert.equal(r3.status, 200);
    assert.equal(JSON.parse(r3.text).id, "resp_direct_ok");
    // seenResponsesBodies[1] 带 reasoning 吃 400，seenResponsesBodies[2] 自动剥离 reasoning 后 200
    assert.equal(seenResponsesBodies.length, 3);
    assert.deepEqual(seenResponsesBodies[1].reasoning, { effort: "high" });
    assert.equal(seenResponsesBodies[2].reasoning, undefined);
    assert.equal(chatCount, 2, "TTL 过期恢复直通后不再降级 chat");
  } finally {
    await proxy.close();
    await up.close();
  }
});

test("Audit 3 P1-3 compact 按模型隔离降级缓存、支持 500 路由降级及 summary 优先剥离", async () => {
  const hits = [];
  const up = await listenServer(async (req, res) => {
    const body = await readJsonBody(req);
    hits.push({ path: req.url, model: body.model, reasoning: body.reasoning ?? null });
    if (req.url === "/v1/responses/compact") {
      if (body.model === "deepseek-v4") {
        res.writeHead(500, { "content-type": "application/json" });
        res.end(JSON.stringify({ error: { message: "This model does not support the Responses API" } }));
        return;
      }
      if (body.model === "o3-mini" && body.reasoning?.summary !== undefined) {
        res.writeHead(400, { "content-type": "application/json" });
        res.end(JSON.stringify({ error: { message: "Your organization must be verified to generate reasoning summaries" } }));
        return;
      }
      res.writeHead(200, { "content-type": "application/json" });
      res.end(JSON.stringify({
        id: `cmp_${body.model}`,
        object: "response.compaction",
        output: [{ id: "m1", type: "message", role: "assistant", status: "completed", content: [{ type: "output_text", text: `native:${body.model}` }] }],
      }));
      return;
    }
    if (req.url === "/v1/chat/completions") {
      res.writeHead(200, { "content-type": "application/json" });
      res.end(JSON.stringify({
        choices: [{ index: 0, message: { role: "assistant", content: `chat:${body.model}` }, finish_reason: "stop" }],
      }));
      return;
    }
    res.writeHead(404); res.end();
  });

  clearResponsesFallbackCache();
  const proxy = await createCodexProxyServer({
    baseUrl: up.baseUrl, apiKey: "sk-cmp-iso", wireApi: "responses", model: "gpt-5.4",
    fallbackToChatOn404: true, allowLoopback: true, registerGlobal: false,
  });
  const sampleInput = [{ type: "message", role: "user", content: [{ type: "input_text", text: "hello" }] }];
  try {
    // 1) deepseek-v4 吃 500 路由不支持 -> 降级 Chat，并只缓存 baseUrl::deepseek-v4
    const rDs = await httpPostRaw(proxy.port, "/v1/responses/compact", proxy.token, { model: "deepseek-v4", input: sampleInput });
    assert.equal(rDs.status, 200);
    assert.equal(JSON.parse(rDs.text).output[0].content[0].text, "chat:deepseek-v4");

    // 2) 同代理上的 gpt-5.4 仍直通 /v1/responses/compact（绝不被 deepseek-v4 污染）
    hits.length = 0;
    const rGpt = await httpPostRaw(proxy.port, "/v1/responses/compact", proxy.token, { model: "gpt-5.4", input: sampleInput });
    assert.equal(rGpt.status, 200);
    assert.equal(JSON.parse(rGpt.text).output[0].content[0].text, "native:gpt-5.4");
    assert.deepEqual(hits.map((h) => h.path), ["/v1/responses/compact"]);

    // 3) deepseek-v4 二次 compact 命中按模型缓存，直接走 Chat
    hits.length = 0;
    const rDs2 = await httpPostRaw(proxy.port, "/v1/responses/compact", proxy.token, { model: "deepseek-v4", input: sampleInput });
    assert.equal(rDs2.status, 200);
    assert.deepEqual(hits.map((h) => h.path), ["/v1/chat/completions"]);

    // 4) o3-mini 带 summary+effort 吃 verified 400 -> 仅删 summary，保留 effort
    hits.length = 0;
    const rO3 = await httpPostRaw(proxy.port, "/v1/responses/compact", proxy.token, {
      model: "o3-mini", input: sampleInput, reasoning: { effort: "high", summary: "auto" },
    });
    assert.equal(rO3.status, 200);
    assert.deepEqual(hits.map((h) => h.reasoning), [{ effort: "high", summary: "auto" }, { effort: "high" }]);
  } finally {
    clearResponsesFallbackCache();
    await proxy.close();
    await up.close();
  }
});
