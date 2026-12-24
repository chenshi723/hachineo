import fs from "node:fs";
import http from "node:http";
import os from "node:os";
import path from "node:path";
import zlib from "node:zlib";
import { test, after } from "node:test";
import assert from "node:assert/strict";

const tmpHome = fs.mkdtempSync(path.join(os.tmpdir(), "openaicompat-keepalive-"));
process.env.CCAPP_TEST = "1";
process.env.CCAPP_HOME = tmpHome;
if (!process.env.CCAPP_WORKSPACE) {
  const ws = path.join(tmpHome, "ws");
  fs.mkdirSync(ws, { recursive: true });
  process.env.CCAPP_WORKSPACE = ws;
}

const { _setSealed } = await import("../gw/edition.mjs");
_setSealed(false);
const {
  closeOpenAiIngress,
  destroyUpstreamAgents,
  ensureOpenAiIngress,
} = await import("../gw/openaicompat.mjs");

after(() => {
  closeOpenAiIngress();
  destroyUpstreamAgents();
  try { fs.rmSync(tmpHome, { recursive: true, force: true }); } catch { /* 清理临时目录失败可忽略 */ }
});

async function startTrackedUpstream(handler) {
  let connections = 0;
  let requests = 0;
  const activeSockets = new Set();
  const srv = http.createServer((req, res) => {
    requests++;
    handler(req, res, { reqIndex: requests, connections });
  });
  srv.keepAliveTimeout = 30_000;
  srv.on("connection", (sock) => {
    connections++;
    activeSockets.add(sock);
    sock.on("close", () => activeSockets.delete(sock));
  });
  await new Promise((ok) => srv.listen(0, "127.0.0.1", ok));
  const { port } = srv.address();
  return {
    baseUrl: `http://127.0.0.1:${port}/v1`,
    get connections() { return connections; },
    get requests() { return requests; },
    get activeSockets() { return activeSockets; },
    close: () => new Promise((ok) => {
      try { srv.closeAllConnections?.(); } catch { /* 忽略清理异常 */ }
      srv.close(() => ok());
    }),
  };
}

function readBody(req) {
  return new Promise((resolve, reject) => {
    const chunks = [];
    req.on("data", (c) => chunks.push(c));
    req.on("end", () => resolve(Buffer.concat(chunks).toString("utf8")));
    req.on("error", reject);
  });
}

async function waitFor(pred, ms = 3000) {
  const t0 = Date.now();
  while (Date.now() - t0 < ms) {
    if (pred()) return true;
    await new Promise((r) => setTimeout(r, 15));
  }
  return Boolean(pred());
}

test("keep-alive 连接池：连续 JSON / SSE / 分片 SSE / gzip SSE / 400 降级均复用同一条 TCP 连接，且忽略代理环境变量", async () => {
  let mode = "json";
  let seen400 = false;
  const up = await startTrackedUpstream(async (req, res) => {
    const body = JSON.parse(await readBody(req));
    if (mode === "json") {
      res.writeHead(200, { "content-type": "application/json" });
      res.end(JSON.stringify({
        choices: [{ index: 0, message: { role: "assistant", content: `reply:${body.messages.at(-1).content}` }, finish_reason: "stop" }],
      }));
      return;
    }
    if (mode === "sse_single") {
      res.writeHead(200, { "content-type": "text/event-stream" });
      res.end('data: {"choices":[{"index":0,"delta":{"content":"sse-single"},"finish_reason":"stop"}]}\n\ndata: [DONE]\n\n');
      return;
    }
    if (mode === "sse_split") {
      res.writeHead(200, { "content-type": "text/event-stream" });
      res.write('data: {"choices":[{"index":0,"delta":{"content":"sse-split"}}]}\n\n');
      setTimeout(() => {
        res.write('data: {"choices":[{"index":0,"delta":{},"finish_reason":"stop"}]}\n\ndata: [DONE]\n\n');
        res.end();
      }, 5);
      return;
    }
    if (mode === "sse_gzip") {
      res.writeHead(200, { "content-type": "text/event-stream", "content-encoding": "gzip" });
      const payload = Buffer.from('data: {"choices":[{"index":0,"delta":{"content":"sse-gzip"},"finish_reason":"stop"}]}\n\ndata: [DONE]\n\n');
      res.end(zlib.gzipSync(payload));
      return;
    }
    if (mode === "fallback400") {
      if (!seen400) {
        seen400 = true;
        res.writeHead(400, { "content-type": "application/json" });
        res.end(JSON.stringify({ error: { message: "Unsupported parameter: 'max_tokens' is not supported; use 'max_completion_tokens'." } }));
        return;
      }
      res.writeHead(200, { "content-type": "application/json" });
      res.end(JSON.stringify({
        choices: [{ index: 0, message: { role: "assistant", content: `ok-cap:${body.max_completion_tokens}` }, finish_reason: "stop" }],
      }));
    }
  });

  const prevHttpProxy = process.env.HTTP_PROXY;
  const prevHttpsProxy = process.env.HTTPS_PROXY;
  process.env.HTTP_PROXY = "http://127.0.0.1:1";
  process.env.HTTPS_PROXY = "http://127.0.0.1:1";

  try {
    closeOpenAiIngress();
    const p = { id: "openai", protocol: "openai", baseUrl: up.baseUrl, apiKey: "sk-keepalive-pool-123456", defaultModel: "gpt-4o" };
    const ing = await ensureOpenAiIngress(p);

    // 1) 连续 3 次非流式 JSON 请求
    for (let i = 1; i <= 3; i++) {
      const r = await fetch(`${ing.url}/v1beta/models/gemini:generateContent`, {
        method: "POST",
        headers: { "x-goog-api-key": ing.key, "content-type": "application/json" },
        body: JSON.stringify({ contents: [{ role: "user", parts: [{ text: `msg-${i}` }] }] }),
      });
      assert.equal(r.status, 200);
      const j = await r.json();
      assert.equal(j.candidates[0].content.parts[0].text, `reply:msg-${i}`);
    }
    assert.equal(up.connections, 1, "连续 3 次非流式请求必须复用同一条 TCP 连接");

    // 2) 连续 2 次单包 SSE 请求
    mode = "sse_single";
    for (let i = 0; i < 2; i++) {
      const r = await fetch(`${ing.url}/v1beta/models/gemini:streamGenerateContent?alt=sse`, {
        method: "POST",
        headers: { "x-goog-api-key": ing.key, "content-type": "application/json" },
        body: JSON.stringify({ contents: [{ role: "user", parts: [{ text: "s1" }] }] }),
      });
      assert.equal(r.status, 200);
      const txt = await r.text();
      assert.ok(txt.includes("sse-single"));
    }
    assert.equal(up.connections, 1, "单包 SSE 流式请求必须复用同一条 TCP 连接");

    // 3) 分片写 SSE（data:[DONE] 与 end 分开落包）
    mode = "sse_split";
    for (let i = 0; i < 2; i++) {
      const r = await fetch(`${ing.url}/v1beta/models/gemini:streamGenerateContent?alt=sse`, {
        method: "POST",
        headers: { "x-goog-api-key": ing.key, "content-type": "application/json" },
        body: JSON.stringify({ contents: [{ role: "user", parts: [{ text: "s2" }] }] }),
      });
      assert.equal(r.status, 200);
      const txt = await r.text();
      assert.ok(txt.includes("sse-split"));
      await new Promise((ok) => setTimeout(ok, 15));
    }
    assert.equal(up.connections, 1, "分片 SSE 流式请求排空尾字节后必须复用同一条 TCP 连接");

    // 4) gzip 压缩 SSE 请求
    mode = "sse_gzip";
    const rGz = await fetch(`${ing.url}/v1beta/models/gemini:streamGenerateContent?alt=sse`, {
      method: "POST",
      headers: { "x-goog-api-key": ing.key, "content-type": "application/json" },
      body: JSON.stringify({ contents: [{ role: "user", parts: [{ text: "gz" }] }] }),
    });
    assert.equal(rGz.status, 200);
    assert.ok((await rGz.text()).includes("sse-gzip"));
    await new Promise((ok) => setTimeout(ok, 15));
    assert.equal(up.connections, 1, "gzip SSE 请求必须复用同一条 TCP 连接");

    // 5) 400 参数降级重试也复用连接
    mode = "fallback400";
    const r400 = await fetch(`${ing.url}/v1beta/models/gemini:generateContent`, {
      method: "POST",
      headers: { "x-goog-api-key": ing.key, "content-type": "application/json" },
      body: JSON.stringify({ generationConfig: { maxOutputTokens: 256 }, contents: [{ role: "user", parts: [{ text: "fb" }] }] }),
    });
    assert.equal(r400.status, 200);
    const j400 = await r400.json();
    assert.equal(j400.candidates[0].content.parts[0].text, "ok-cap:256");
    assert.equal(up.connections, 1, "400 小错体降级重试后也应复用同一条 TCP 连接");
    assert.equal(up.requests, 10, "总计 10 次上游请求全部走 1 条 TCP 连接");

    // 6) 独立连接池：不得污染全局 http.globalAgent
    assert.equal(Object.keys(http.globalAgent.freeSockets).length, 0, "不得把上游连接放进 http.globalAgent");

    // 7) closeOpenAiIngress() 必须立即销毁池中空闲连接，不留悬空句柄
    assert.equal(up.activeSockets.size, 1, "关闭前池中应保活 1 条空闲连接");
    closeOpenAiIngress();
    const drained = await waitFor(() => up.activeSockets.size === 0, 2000);
    assert.equal(drained, true, "closeOpenAiIngress() 必须销毁全部上游池连接");
  } finally {
    if (prevHttpProxy === undefined) delete process.env.HTTP_PROXY; else process.env.HTTP_PROXY = prevHttpProxy;
    if (prevHttpsProxy === undefined) delete process.env.HTTPS_PROXY; else process.env.HTTPS_PROXY = prevHttpsProxy;
    closeOpenAiIngress();
    await up.close();
  }
});

test("陈旧 keep-alive 连接自动恢复：复用连接在响应头前断链时透明用新连接重试一次（JSON 与 SSE）", async () => {
  let dropNext = false;
  const up = await startTrackedUpstream(async (req, res, { reqIndex }) => {
    if (dropNext) {
      dropNext = false;
      // 模拟 CDN / 代理在复用连接收到请求后、响应头到达前静默重置/关闭连接
      req.socket.destroy();
      return;
    }
    const body = JSON.parse(await readBody(req));
    if (body.stream) {
      res.writeHead(200, { "content-type": "text/event-stream" });
      res.end(`data: {"choices":[{"index":0,"delta":{"content":"sse-ok-${reqIndex}"},"finish_reason":"stop"}]}\n\ndata: [DONE]\n\n`);
      return;
    }
    res.writeHead(200, { "content-type": "application/json" });
    res.end(JSON.stringify({
      choices: [{ index: 0, message: { role: "assistant", content: `json-ok-${reqIndex}` }, finish_reason: "stop" }],
    }));
  });

  try {
    closeOpenAiIngress();
    const p = { id: "openai", protocol: "openai", baseUrl: up.baseUrl, apiKey: "sk-stale-retry-123456", defaultModel: "gpt-4o" };
    const ing = await ensureOpenAiIngress(p);

    // 第 1 次预热连接池
    const r1 = await fetch(`${ing.url}/v1beta/models/gemini:generateContent`, {
      method: "POST",
      headers: { "x-goog-api-key": ing.key, "content-type": "application/json" },
      body: JSON.stringify({ contents: [{ role: "user", parts: [{ text: "warm" }] }] }),
    });
    assert.equal(r1.status, 200);
    assert.equal(up.connections, 1);

    // 第 2 次命中池中旧连接但上游静默断链 -> 自动用新连接重试 1 次并透明返回 200
    dropNext = true;
    const r2 = await fetch(`${ing.url}/v1beta/models/gemini:generateContent`, {
      method: "POST",
      headers: { "x-goog-api-key": ing.key, "content-type": "application/json" },
      body: JSON.stringify({ contents: [{ role: "user", parts: [{ text: "stale-json" }] }] }),
    });
    assert.equal(r2.status, 200, "复用旧连接半关闭必须透明恢复为 200");
    const j2 = await r2.json();
    assert.equal(j2.candidates[0].content.parts[0].text, "json-ok-3");
    assert.equal(up.connections, 2, "陈旧连接失败后应新开 1 条连接重试");
    assert.equal(up.requests, 3, "热身 1 次 + 旧连接失败 1 次 + 新连接重试 1 次");

    // 再次预热池连接，随后测试 SSE 流式请求命中陈旧连接也能透明恢复
    const r3 = await fetch(`${ing.url}/v1beta/models/gemini:streamGenerateContent?alt=sse`, {
      method: "POST",
      headers: { "x-goog-api-key": ing.key, "content-type": "application/json" },
      body: JSON.stringify({ contents: [{ role: "user", parts: [{ text: "warm-sse" }] }] }),
    });
    assert.equal(r3.status, 200);
    await r3.text();
    const connsBeforeDrop = up.connections;

    dropNext = true;
    const r4 = await fetch(`${ing.url}/v1beta/models/gemini:streamGenerateContent?alt=sse`, {
      method: "POST",
      headers: { "x-goog-api-key": ing.key, "content-type": "application/json" },
      body: JSON.stringify({ contents: [{ role: "user", parts: [{ text: "stale-sse" }] }] }),
    });
    assert.equal(r4.status, 200, "SSE 复用旧连接断链也必须透明恢复为 200");
    const txt4 = await r4.text();
    assert.ok(txt4.includes("sse-ok-"));
    assert.equal(up.connections, connsBeforeDrop + 1);
  } finally {
    closeOpenAiIngress();
    await up.close();
  }
});

test("防误重发与防死循环：新连接立即断链绝不重试；复用连接重试仍失败最多重试 1 次", async () => {
  let mode = "drop_all";
  const up = await startTrackedUpstream((req, res) => {
    if (mode === "warm") {
      res.writeHead(200, { "content-type": "application/json" });
      res.end(JSON.stringify({ choices: [{ index: 0, message: { role: "assistant", content: "ok" }, finish_reason: "stop" }] }));
      return;
    }
    req.socket.destroy();
  });

  try {
    closeOpenAiIngress();
    const p = { id: "openai", protocol: "openai", baseUrl: up.baseUrl, apiKey: "sk-no-loop-123456", defaultModel: "gpt-4o" };
    const ing = await ensureOpenAiIngress(p);

    // 1) 新连接（池为空，reusedSocket=false）立即被上游关闭 -> 绝不静默重发
    mode = "drop_all";
    const rFresh = await fetch(`${ing.url}/v1beta/models/gemini:generateContent`, {
      method: "POST",
      headers: { "x-goog-api-key": ing.key, "content-type": "application/json" },
      body: JSON.stringify({ contents: [{ role: "user", parts: [{ text: "fresh-fail" }] }] }),
    });
    assert.equal(rFresh.status, 502);
    assert.equal(up.requests, 1, "全新连接立即断链绝不能重试双发");
    assert.equal(up.connections, 1);

    // 2) 预热 1 条池连接，随后所有连接都断 -> 复用连接触发 1 次重试后立即报错，绝不循环
    mode = "warm";
    const rWarm = await fetch(`${ing.url}/v1beta/models/gemini:generateContent`, {
      method: "POST",
      headers: { "x-goog-api-key": ing.key, "content-type": "application/json" },
      body: JSON.stringify({ contents: [{ role: "user", parts: [{ text: "warm" }] }] }),
    });
    assert.equal(rWarm.status, 200);
    const reqsAfterWarm = up.requests;

    mode = "drop_all";
    const rRetryFail = await fetch(`${ing.url}/v1beta/models/gemini:generateContent`, {
      method: "POST",
      headers: { "x-goog-api-key": ing.key, "content-type": "application/json" },
      body: JSON.stringify({ contents: [{ role: "user", parts: [{ text: "double-fail" }] }] }),
    });
    assert.equal(rRetryFail.status, 502);
    assert.equal(up.requests - reqsAfterWarm, 2, "复用连接失败最多重试 1 次（总计 2 次尝试），绝不循环");
  } finally {
    closeOpenAiIngress();
    await up.close();
  }
});

test("非陈旧连接错误（ECONNREFUSED）绝不触发重试并快速返回 502", async () => {
  // 申请一个临时端口并立即关闭，确保 ECONNREFUSED
  const probe = http.createServer();
  await new Promise((ok) => probe.listen(0, "127.0.0.1", ok));
  const deadPort = probe.address().port;
  await new Promise((ok) => probe.close(ok));

  try {
    closeOpenAiIngress();
    const p = { id: "openai", protocol: "openai", baseUrl: `http://127.0.0.1:${deadPort}/v1`, apiKey: "sk-refused-123456", defaultModel: "gpt-4o" };
    const ing = await ensureOpenAiIngress(p);
    const r = await fetch(`${ing.url}/v1beta/models/gemini:generateContent`, {
      method: "POST",
      headers: { "x-goog-api-key": ing.key, "content-type": "application/json" },
      body: JSON.stringify({ contents: [{ role: "user", parts: [{ text: "refused" }] }] }),
    });
    assert.equal(r.status, 502);
  } finally {
    closeOpenAiIngress();
  }
});

test("主动销毁上游连接池（destroyUpstreamAgents）中断在途复用请求时，绝不触发幽灵重试", async () => {
  let holdResolve = null;
  let heldStarted = null;
  const up = await startTrackedUpstream(async (req, res, { reqIndex }) => {
    if (reqIndex === 1) {
      res.writeHead(200, { "content-type": "application/json" });
      res.end(JSON.stringify({ choices: [{ index: 0, message: { role: "assistant", content: "warm" }, finish_reason: "stop" }] }));
      return;
    }
    if (reqIndex === 2) {
      heldStarted?.();
      await new Promise((ok) => { holdResolve = ok; });
      if (!res.destroyed && !res.writableEnded) {
        res.writeHead(200, { "content-type": "application/json" });
        res.end(JSON.stringify({ choices: [{ index: 0, message: { role: "assistant", content: "late" }, finish_reason: "stop" }] }));
      }
      return;
    }
    res.writeHead(200, { "content-type": "application/json" });
    res.end(JSON.stringify({ choices: [{ index: 0, message: { role: "assistant", content: "GHOST" }, finish_reason: "stop" }] }));
  });

  try {
    closeOpenAiIngress();
    const p = { id: "openai", protocol: "openai", baseUrl: up.baseUrl, apiKey: "sk-ghost-guard-123456", defaultModel: "gpt-4o" };
    const ing = await ensureOpenAiIngress(p);

    // 1) 预热 1 条池连接
    const r1 = await fetch(`${ing.url}/v1beta/models/gemini:generateContent`, {
      method: "POST",
      headers: { "x-goog-api-key": ing.key, "content-type": "application/json" },
      body: JSON.stringify({ contents: [{ role: "user", parts: [{ text: "warm" }] }] }),
    });
    assert.equal(r1.status, 200);
    assert.equal(up.connections, 1);

    // 2) 发起第 2 次请求命中复用连接并卡在响应头前，此时主动销毁上游连接池
    const req2Reached = new Promise((ok) => { heldStarted = ok; });
    const p2 = fetch(`${ing.url}/v1beta/models/gemini:generateContent`, {
      method: "POST",
      headers: { "x-goog-api-key": ing.key, "content-type": "application/json" },
      body: JSON.stringify({ contents: [{ role: "user", parts: [{ text: "in-flight" }] }] }),
    });
    await req2Reached;
    destroyUpstreamAgents();
    const r2 = await p2;
    assert.equal(r2.status, 502, "连接池被主动销毁后应直接失败返回 502");
    assert.equal(up.requests, 2, "主动销毁连接池绝不能触发第 3 次幽灵重发");
  } finally {
    holdResolve?.();
    closeOpenAiIngress();
    await up.close();
  }
});
