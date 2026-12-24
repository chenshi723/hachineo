import assert from "node:assert/strict";
import { spawn } from "node:child_process";
import crypto from "node:crypto";
import fs from "node:fs";
import http from "node:http";
import net from "node:net";
import os from "node:os";
import path from "node:path";
import { after, test } from "node:test";
import { fileURLToPath } from "node:url";
import zlib from "node:zlib";

const HERE = path.dirname(fileURLToPath(import.meta.url));
const tmpHome = fs.mkdtempSync(path.join(os.tmpdir(), "openaicompat-adv-"));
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
  getOpenAiBridgeStats,
} = await import("../gw/openaicompat.mjs");

after(() => {
  closeOpenAiIngress();
  destroyUpstreamAgents();
  try { fs.rmSync(tmpHome, { recursive: true, force: true }); } catch { /* 清理临时目录失败可忽略 */ }
});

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

async function startTrackedUpstream(handler) {
  let connections = 0;
  let requests = 0;
  const activeSockets = new Set();
  const socketReqCounts = new WeakMap();
  const srv = http.createServer((req, res) => {
    requests++;
    const sockReqs = (socketReqCounts.get(req.socket) || 0) + 1;
    socketReqCounts.set(req.socket, sockReqs);
    Promise.resolve(handler(req, res, { reqIndex: requests, connections, sockReqs })).catch(() => {
      try { req.socket.destroy(); } catch { /* 忽略清理异常 */ }
    });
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
    port,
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

function withProcessErrorGuard(fn) {
  const unexpected = [];
  const onRej = (err) => unexpected.push({ kind: "unhandledRejection", err });
  const onExc = (err) => unexpected.push({ kind: "uncaughtException", err });
  process.on("unhandledRejection", onRej);
  process.on("uncaughtException", onExc);
  return Promise.resolve()
    .then(() => fn(unexpected))
    .finally(() => {
      process.off("unhandledRejection", onRej);
      process.off("uncaughtException", onExc);
    });
}

async function sendSentinel(ing, tag, { stream = false } = {}) {
  const nonce = `SENTINEL-${tag}-${crypto.randomBytes(8).toString("hex")}`;
  const op = stream ? "streamGenerateContent?alt=sse" : "generateContent";
  const r = await fetch(`${ing.url}/v1beta/models/gemini:${op}`, {
    method: "POST",
    headers: { "x-goog-api-key": ing.key, "content-type": "application/json" },
    body: JSON.stringify({ contents: [{ role: "user", parts: [{ text: `SENTINEL:${nonce}` }] }] }),
  });
  assert.equal(r.status, 200, `[${tag}] 哨兵请求必须返回 HTTP 200，实际 ${r.status}`);
  if (stream) {
    const raw = await r.text();
    const frames = raw
      .split(/\r?\n\r?\n/)
      .map((s) => s.trim())
      .filter((s) => s.startsWith("data:"))
      .map((s) => JSON.parse(s.slice(5).trim()));
    const combined = frames
      .flatMap((f) => f.candidates?.[0]?.content?.parts || [])
      .map((p) => p.text || "")
      .join("");
    assert.equal(combined, `OK:${nonce}`, `[${tag}] SSE 哨兵正文被污染！实际=${JSON.stringify(combined)}`);
  } else {
    const j = await r.json();
    const text = j.candidates?.[0]?.content?.parts?.[0]?.text;
    assert.equal(text, `OK:${nonce}`, `[${tag}] JSON 哨兵正文被污染！实际=${JSON.stringify(text)}`);
  }
  assert.equal(Object.keys(http.globalAgent.freeSockets).length, 0, `[${tag}] 不得污染 http.globalAgent.freeSockets`);
  assert.equal(Object.keys(http.globalAgent.sockets).length, 0, `[${tag}] 不得污染 http.globalAgent.sockets`);
}

// ── 1. HTTP Keep-Alive Desync / Response Poisoning Brutal Gauntlet ──────────
test("adversarial gauntlet：9 类极端异常响应逐一紧接哨兵请求，零串台污染、零未捕获异常、零 globalAgent 泄漏", async () => {
  await withProcessErrorGuard(async (unexpected) => {
    let scenario = "sentinel";
    let scenarioHook = null;
    const timers = new Set();
    const addTimer = (fn, ms) => {
      const t = setTimeout(() => {
        timers.delete(t);
        fn();
      }, ms);
      timers.add(t);
      return t;
    };

    const up = await startTrackedUpstream(async (req, res) => {
      const rawBody = await readBody(req);
      let body = null;
      try { body = JSON.parse(rawBody); } catch { /* 忽略非 JSON */ }
      const lastText = String(body?.messages?.at(-1)?.content || "");

      // 哨兵请求始终返回精确 nonce，检验前序异常绝未污染复用连接
      if (lastText.startsWith("SENTINEL:")) {
        const nonce = lastText.slice("SENTINEL:".length);
        if (body?.stream) {
          res.writeHead(200, { "content-type": "text/event-stream" });
          res.end(`data: {"choices":[{"index":0,"delta":{"content":"OK:${nonce}"},"finish_reason":"stop"}]}\n\ndata: [DONE]\n\n`);
        } else {
          res.writeHead(200, { "content-type": "application/json" });
          res.end(JSON.stringify({
            choices: [{ index: 0, message: { role: "assistant", content: `OK:${nonce}` }, finish_reason: "stop" }],
          }));
        }
        return;
      }

      if (scenario === "sse_trailing_64k_burst") {
        res.writeHead(200, { "content-type": "text/event-stream" });
        res.write('data: {"choices":[{"index":0,"delta":{"content":"burst-ok"},"finish_reason":"stop"}]}\n\ndata: [DONE]\n\n');
        res.write("POISON_TRAILING_64K_".repeat(3300));
        res.end();
        return;
      }

      if (scenario === "sse_trailing_64k_chunked") {
        res.writeHead(200, { "content-type": "text/event-stream" });
        res.write('data: {"choices":[{"index":0,"delta":{"content":"chunked-ok"},"finish_reason":"stop"}]}\n\ndata: [DONE]\n\n');
        let left = 16;
        const pump = () => {
          if (res.destroyed || res.writableEnded || left <= 0) {
            if (!res.destroyed && !res.writableEnded) res.end();
            return;
          }
          left--;
          res.write("POISON_CHUNK_4K_".repeat(256));
          addTimer(pump, 2);
        };
        addTimer(pump, 2);
        return;
      }

      if (scenario === "sse_done_hang_200ms") {
        res.writeHead(200, { "content-type": "text/event-stream" });
        res.write('data: {"choices":[{"index":0,"delta":{"content":"hang-ok"},"finish_reason":"stop"}]}\n\ndata: [DONE]\n\n');
        // 故意挂起 200ms (> 50ms drainUpstreamForReuse 超时) 不发 chunked EOF，随后再试图写毒字节
        addTimer(() => {
          if (!res.destroyed && !res.writableEnded) {
            try { res.write("data: POISON_LATE_AFTER_HANG\n\n"); res.end(); } catch { /* 已销毁 */ }
          }
        }, 200);
        return;
      }

      if (scenario === "gzip_sse_trailing_16k") {
        res.writeHead(200, { "content-type": "text/event-stream", "content-encoding": "gzip" });
        // 不可压缩随机字节保证压缩后远超 16 KiB，且先 flush [DONE] 再滞后写入压缩垃圾
        const gz = zlib.createGzip();
        gz.pipe(res);
        gz.write('data: {"choices":[{"index":0,"delta":{"content":"gzip-trail-ok"},"finish_reason":"stop"}]}\n\ndata: [DONE]\n\n');
        gz.flush(zlib.constants.Z_SYNC_FLUSH, () => {
          addTimer(() => {
            if (res.destroyed || res.writableEnded) return;
            const junk = crypto.randomBytes(20 * 1024).toString("base64");
            gz.end(`\n\n: ${junk}\n\n`);
          }, 4);
        });
        return;
      }

      if (scenario === "gzip_corrupt_midstream") {
        res.writeHead(200, { "content-type": "text/event-stream", "content-encoding": "gzip" });
        const gz = zlib.createGzip();
        const prefixChunks = [];
        gz.on("data", (c) => prefixChunks.push(c));
        gz.write('data: {"choices":[{"index":0,"delta":{"content":"gzip-part1"}}]}\n\n');
        gz.flush(zlib.constants.Z_SYNC_FLUSH, () => {
          res.write(Buffer.concat(prefixChunks));
          addTimer(() => {
            if (res.destroyed || res.writableEnded) return;
            // 写入非法 deflate/gzip 损坏字节流
            res.write(Buffer.from([0xff, 0x00, 0xde, 0xad, 0xbe, 0xef, 0x13, 0x37, 0x99, 0xaa, 0xbb, 0xcc]));
            res.end();
          }, 5);
        });
        return;
      }

      if (scenario === "gzip_corrupt_post_done") {
        res.writeHead(200, { "content-type": "text/event-stream", "content-encoding": "gzip" });
        const good = zlib.gzipSync(Buffer.from('data: {"choices":[{"index":0,"delta":{"content":"gzip-done-corrupt"},"finish_reason":"stop"}]}\n\ndata: [DONE]\n\n'));
        res.write(good);
        addTimer(() => {
          if (res.destroyed || res.writableEnded) return;
          // 在合法 gzip 成员之后追加损坏字节触发 drain 阶段 Gunzip error
          res.write(Buffer.from([0x1f, 0x8b, 0x08, 0x00, 0xff, 0xff, 0xde, 0xad, 0xbe, 0xef]));
          res.end();
        }, 4);
        return;
      }

      if (scenario === "http_400_128k_error") {
        res.writeHead(400, { "content-type": "application/json" });
        const bigPad = "E".repeat(128 * 1024);
        res.end(JSON.stringify({ error: { message: `bad param: ${bigPad} POISON_TAIL_400` } }));
        return;
      }

      if (scenario === "http_500_empty_close") {
        res.writeHead(500, { "content-length": "0", connection: "close" });
        res.end();
        return;
      }

      if (scenario === "http_200_json_truncated_rst") {
        res.writeHead(200, { "content-type": "application/json", "content-length": "512" });
        res.write('{"choices":[{"index":0,"message":{"role":"assistant","content":"TRUNCATED_POISON');
        addTimer(() => { req.socket.destroy(); }, 5);
        return;
      }

      if (scenario === "midstream_client_abort") {
        res.writeHead(200, { "content-type": "text/event-stream" });
        res.write('data: {"choices":[{"index":0,"delta":{"content":"first-sse-chunk"}}]}\n\n');
        let seq = 0;
        const drip = () => {
          if (res.destroyed || res.writableEnded || seq >= 25) return;
          seq++;
          res.write(`data: {"choices":[{"index":0,"delta":{"content":"POISON_ABORT_${seq}"}}]}\n\n`);
          addTimer(drip, 5);
        };
        addTimer(drip, 5);
        return;
      }

      if (scenario === "slow_preheader_disconnect") {
        scenarioHook?.();
        addTimer(() => {
          if (!res.destroyed && !res.writableEnded) {
            try {
              res.writeHead(200, { "content-type": "application/json" });
              res.end(JSON.stringify({ choices: [{ index: 0, message: { role: "assistant", content: "POISON_SLOW_PREHEADER" }, finish_reason: "stop" }] }));
            } catch { /* 已断开 */ }
          }
        }, 60);
        return;
      }

      res.writeHead(500);
      res.end("unknown scenario");
    });

    try {
      closeOpenAiIngress();
      const ing = await ensureOpenAiIngress({
        id: "openai",
        protocol: "openai",
        baseUrl: up.baseUrl,
        apiKey: "sk-gauntlet-secret-12345678",
        defaultModel: "gpt-4o",
      });

      // 预热连接池
      await sendSentinel(ing, "warmup");
      assert.equal(up.connections, 1);

      // Step 1a: SSE [DONE] + 64 KiB trailing burst
      scenario = "sse_trailing_64k_burst";
      {
        const r = await fetch(`${ing.url}/v1beta/models/gemini:streamGenerateContent?alt=sse`, {
          method: "POST",
          headers: { "x-goog-api-key": ing.key, "content-type": "application/json" },
          body: JSON.stringify({ contents: [{ role: "user", parts: [{ text: "step1a" }] }] }),
        });
        assert.equal(r.status, 200);
        const txt = await r.text();
        assert.ok(txt.includes("burst-ok"));
        assert.equal(txt.includes("POISON_TRAILING"), false);
      }
      await sendSentinel(ing, "after-1a-json", { stream: false });
      await sendSentinel(ing, "after-1a-sse", { stream: true });

      // Step 1b: SSE [DONE] + 64 KiB trailing delayed chunks (>4096 drain cap)
      scenario = "sse_trailing_64k_chunked";
      {
        const r = await fetch(`${ing.url}/v1beta/models/gemini:streamGenerateContent?alt=sse`, {
          method: "POST",
          headers: { "x-goog-api-key": ing.key, "content-type": "application/json" },
          body: JSON.stringify({ contents: [{ role: "user", parts: [{ text: "step1b" }] }] }),
        });
        assert.equal(r.status, 200);
        const txt = await r.text();
        assert.ok(txt.includes("chunked-ok"));
        assert.equal(txt.includes("POISON_CHUNK"), false);
      }
      await sendSentinel(ing, "after-1b-json", { stream: false });

      // Step 2: SSE [DONE] + hang 200ms (>50ms drain timeout) without EOF
      scenario = "sse_done_hang_200ms";
      {
        const t0 = Date.now();
        const r = await fetch(`${ing.url}/v1beta/models/gemini:streamGenerateContent?alt=sse`, {
          method: "POST",
          headers: { "x-goog-api-key": ing.key, "content-type": "application/json" },
          body: JSON.stringify({ contents: [{ role: "user", parts: [{ text: "step2" }] }] }),
        });
        assert.equal(r.status, 200);
        const txt = await r.text();
        const elapsed = Date.now() - t0;
        assert.ok(txt.includes("hang-ok"));
        assert.equal(txt.includes("POISON_LATE"), false);
        // 应在收到 [DONE] 后立即返回客户端并立刻释放并发槽位（后台排空绝不占用 active），绝不阻塞等满 200ms
        assert.ok(elapsed < 180, `SSE [DONE] 后挂起不应拖满 200ms，实测 ${elapsed}ms`);
        assert.equal(getOpenAiBridgeStats()?.active, 0, "SSE [DONE] 返回后必须立刻释放 active 并发槽位，绝不能被后台排空阻塞");
      }
      await sendSentinel(ing, "after-2-sse", { stream: true });
      await sendSentinel(ing, "after-2-json", { stream: false });

      // Step 3: Gzip SSE + [DONE] + 16+ KiB trailing compressed junk
      scenario = "gzip_sse_trailing_16k";
      {
        const r = await fetch(`${ing.url}/v1beta/models/gemini:streamGenerateContent?alt=sse`, {
          method: "POST",
          headers: { "x-goog-api-key": ing.key, "content-type": "application/json" },
          body: JSON.stringify({ contents: [{ role: "user", parts: [{ text: "step3" }] }] }),
        });
        assert.equal(r.status, 200);
        const txt = await r.text();
        assert.ok(txt.includes("gzip-trail-ok"));
      }
      await sendSentinel(ing, "after-3-json", { stream: false });

      // Step 4a: Gzip SSE with corrupted gzip bytes mid-stream
      scenario = "gzip_corrupt_midstream";
      {
        const r = await fetch(`${ing.url}/v1beta/models/gemini:streamGenerateContent?alt=sse`, {
          method: "POST",
          headers: { "x-goog-api-key": ing.key, "content-type": "application/json" },
          body: JSON.stringify({ contents: [{ role: "user", parts: [{ text: "step4a" }] }] }),
        });
        assert.equal(r.status, 200);
        let sawErr = false;
        let partial = "";
        try {
          partial = await r.text();
        } catch {
          sawErr = true;
        }
        assert.ok(sawErr || !partial.includes('"finishReason":"STOP"'), "损坏 gzip 中段应中断流且绝不伪造正常 STOP");
      }
      await sendSentinel(ing, "after-4a-sse", { stream: true });

      // Step 4b: Gzip SSE with corrupted trailing bytes after [DONE]
      scenario = "gzip_corrupt_post_done";
      {
        const r = await fetch(`${ing.url}/v1beta/models/gemini:streamGenerateContent?alt=sse`, {
          method: "POST",
          headers: { "x-goog-api-key": ing.key, "content-type": "application/json" },
          body: JSON.stringify({ contents: [{ role: "user", parts: [{ text: "step4b" }] }] }),
        });
        assert.equal(r.status, 200);
        assert.ok((await r.text()).includes("gzip-done-corrupt"));
      }
      await sendSentinel(ing, "after-4b-json", { stream: false });

      // Step 5: HTTP 400 with 128 KiB error body
      scenario = "http_400_128k_error";
      {
        const r = await fetch(`${ing.url}/v1beta/models/gemini:generateContent`, {
          method: "POST",
          headers: { "x-goog-api-key": ing.key, "content-type": "application/json" },
          body: JSON.stringify({ contents: [{ role: "user", parts: [{ text: "step5" }] }] }),
        });
        assert.equal(r.status, 400);
        const j = await r.json();
        assert.equal(String(j.error?.message || "").includes("POISON_TAIL_400"), false);
      }
      await sendSentinel(ing, "after-5-json", { stream: false });

      // Step 6: HTTP 500 with empty body + Connection: close
      scenario = "http_500_empty_close";
      {
        const r = await fetch(`${ing.url}/v1beta/models/gemini:generateContent`, {
          method: "POST",
          headers: { "x-goog-api-key": ing.key, "content-type": "application/json" },
          body: JSON.stringify({ contents: [{ role: "user", parts: [{ text: "step6" }] }] }),
        });
        assert.equal(r.status, 502);
        await r.text();
      }
      await sendSentinel(ing, "after-6-sse", { stream: true });

      // Step 7: HTTP 200 JSON truncated mid-body + upstream socket RST
      scenario = "http_200_json_truncated_rst";
      {
        const r = await fetch(`${ing.url}/v1beta/models/gemini:generateContent`, {
          method: "POST",
          headers: { "x-goog-api-key": ing.key, "content-type": "application/json" },
          body: JSON.stringify({ contents: [{ role: "user", parts: [{ text: "step7" }] }] }),
        });
        assert.equal(r.status, 502);
        await r.text();
      }
      await sendSentinel(ing, "after-7-json", { stream: false });

      // Step 8: Mid-stream client abort after receiving 1st SSE frame
      scenario = "midstream_client_abort";
      {
        const ac = new AbortController();
        const r = await fetch(`${ing.url}/v1beta/models/gemini:streamGenerateContent?alt=sse`, {
          method: "POST",
          headers: { "x-goog-api-key": ing.key, "content-type": "application/json" },
          body: JSON.stringify({ contents: [{ role: "user", parts: [{ text: "step8" }] }] }),
          signal: ac.signal,
        });
        assert.equal(r.status, 200);
        const reader = r.body.getReader();
        const first = await reader.read();
        assert.equal(first.done, false);
        assert.ok(Buffer.from(first.value).toString("utf8").includes("first-sse-chunk"));
        ac.abort();
        await reader.cancel().catch(() => {});
      }
      await sendSentinel(ing, "after-8-json", { stream: false });
      await sendSentinel(ing, "after-8-sse", { stream: true });

      // Step 9: Upstream slow drip + client disconnect right before headers
      scenario = "slow_preheader_disconnect";
      {
        const reached = new Promise((ok) => { scenarioHook = ok; });
        const ac = new AbortController();
        const pending = fetch(`${ing.url}/v1beta/models/gemini:generateContent`, {
          method: "POST",
          headers: { "x-goog-api-key": ing.key, "content-type": "application/json" },
          body: JSON.stringify({ contents: [{ role: "user", parts: [{ text: "step9" }] }] }),
          signal: ac.signal,
        }).catch(() => null);
        await reached;
        ac.abort();
        await pending;
      }
      await sendSentinel(ing, "after-9-json", { stream: false });
      await sendSentinel(ing, "after-9-sse", { stream: true });

      // 等待迟发定时器全部收尾后再检查一次过程异常与连接池隔离
      await new Promise((r) => setTimeout(r, 220));
      await sendSentinel(ing, "final-check", { stream: false });
      assert.deepEqual(unexpected, [], `全流程绝不能产生 unhandledRejection/uncaughtException，实际: ${unexpected.map((e) => `${e.kind}:${e.err?.message || e.err}`).join("; ")}`);
    } finally {
      for (const t of timers) clearTimeout(t);
      timers.clear();
      closeOpenAiIngress();
      await up.close();
    }
  });
});

// ── 1b. Raw TCP Packet-Level Attack: Headers + Corrupt Chunk Size in Single TCP Segment ──
test("adversarial raw TCP：单包同时发送 200 响应头与损坏 chunked 长度，绝不触发未捕获 IncomingMessage error 崩溃", async () => {
  await withProcessErrorGuard(async (unexpected) => {
    let rawReqCount = 0;
    const rawSrv = net.createServer((sock) => {
      let buf = "";
      sock.on("data", (chunk) => {
        buf += chunk.toString("latin1");
        const hdrEnd = buf.indexOf("\r\n\r\n");
        if (hdrEnd < 0) return;
        const mLen = /content-length:\s*(\d+)/i.exec(buf.slice(0, hdrEnd));
        const cl = mLen ? Number(mLen[1]) : 0;
        if (buf.length < hdrEnd + 4 + cl) return;
        const bodyText = buf.slice(hdrEnd + 4, hdrEnd + 4 + cl);
        buf = buf.slice(hdrEnd + 4 + cl);
        rawReqCount++;
        const parsed = JSON.parse(bodyText);
        const text = String(parsed?.messages?.at(-1)?.content || "");
        if (text.startsWith("SENTINEL:")) {
          const nonce = text.slice("SENTINEL:".length);
          const payload = JSON.stringify({
            choices: [{ index: 0, message: { role: "assistant", content: `OK:${nonce}` }, finish_reason: "stop" }],
          });
          sock.write(`HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: ${Buffer.byteLength(payload)}\r\nConnection: keep-alive\r\n\r\n${payload}`);
          return;
        }
        if (text === "corrupt-gzip-same-packet") {
          sock.write("HTTP/1.1 200 OK\r\nContent-Encoding: gzip\r\nContent-Type: text/event-stream\r\nTransfer-Encoding: chunked\r\n\r\nZZZZ_BAD_CHUNK\r\n");
          return;
        }
        if (text === "gzip-premature-fin") {
          sock.end("HTTP/1.1 200 OK\r\nContent-Encoding: gzip\r\nContent-Type: text/event-stream\r\nContent-Length: 128\r\n\r\n");
          return;
        }
        // 在同一 TCP 分段里紧贴 200 响应头写入非法 chunk size，迫使 Node HTTP 解析器在 emit('response') 同栈抛出 HPE_INVALID_CHUNK_SIZE
        sock.write("HTTP/1.1 200 OK\r\nContent-Type: text/event-stream\r\nTransfer-Encoding: chunked\r\n\r\nZZZZ_BAD_CHUNK\r\n");
      });
    });
    await new Promise((ok) => rawSrv.listen(0, "127.0.0.1", ok));
    const { port } = rawSrv.address();

    try {
      closeOpenAiIngress();
      const ing = await ensureOpenAiIngress({
        id: "openai",
        protocol: "openai",
        baseUrl: `http://127.0.0.1:${port}/v1`,
        apiKey: "sk-raw-tcp-12345678",
        defaultModel: "gpt-4o",
      });

      // 先预热 1 条 keep-alive 连接
      await sendSentinel(ing, "raw-warm");
      // 触发同包头+坏 chunk 攻击
      const rBad = await fetch(`${ing.url}/v1beta/models/gemini:streamGenerateContent?alt=sse`, {
        method: "POST",
        headers: { "x-goog-api-key": ing.key, "content-type": "application/json" },
        body: JSON.stringify({ contents: [{ role: "user", parts: [{ text: "corrupt-same-packet" }] }] }),
      });
      assert.equal(rBad.status, 502);
      await rBad.text();

      // 紧跟干净哨兵
      await sendSentinel(ing, "raw-after-corrupt");
      assert.equal(rawReqCount, 3, "坏 chunk 响应头已到达，绝不能重试双发");

      // 触发同包 gzip + 坏 chunk 攻击（验证 wrapUpstreamBody 不挂死也不抛未捕获异常）
      const rBadGz = await fetch(`${ing.url}/v1beta/models/gemini:streamGenerateContent?alt=sse`, {
        method: "POST",
        headers: { "x-goog-api-key": ing.key, "content-type": "application/json" },
        body: JSON.stringify({ contents: [{ role: "user", parts: [{ text: "corrupt-gzip-same-packet" }] }] }),
      });
      assert.equal(rBadGz.status, 502);
      await rBadGz.text();
      await sendSentinel(ing, "raw-after-corrupt-gzip");

      // 触发同包 gzip + Content-Length:128 + 立即 FIN 提前断链
      const rGzFin = await fetch(`${ing.url}/v1beta/models/gemini:streamGenerateContent?alt=sse`, {
        method: "POST",
        headers: { "x-goog-api-key": ing.key, "content-type": "application/json" },
        body: JSON.stringify({ contents: [{ role: "user", parts: [{ text: "gzip-premature-fin" }] }] }),
      });
      assert.equal(rGzFin.status, 502);
      await rGzFin.text();
      await sendSentinel(ing, "raw-after-gzip-fin");
      assert.equal(rawReqCount, 7, "全部 3 类同包故障均绝不能触发重发");
      assert.deepEqual(unexpected, [], `同包坏 chunk 绝不能抛出 uncaughtException/unhandledRejection: ${unexpected.map((e) => `${e.kind}:${e.err?.message || e.err}`).join("; ")}`);
    } finally {
      closeOpenAiIngress();
      await new Promise((ok) => rawSrv.close(ok));
    }
  });
});

// ── 2. Stale-Socket Retry vs Abort Race & Headers-Already-Sent Reset ──────────
test("stale-socket 竞态防重发：客户端中止并发撞上复用连接断开、以及响应头发出后断链，均绝不向后端重发第 2 次 POST", async () => {
  await withProcessErrorGuard(async (unexpected) => {
    let mode = "warm";
    let onReq2 = null;
    const up = await startTrackedUpstream(async (req, res, { sockReqs }) => {
      if (mode === "warm") {
        await readBody(req);
        res.writeHead(200, { "content-type": "application/json" });
        res.end(JSON.stringify({ choices: [{ index: 0, message: { role: "assistant", content: "warm-ok" }, finish_reason: "stop" }] }));
        return;
      }
      if (mode === "abort_race") {
        await readBody(req);
        assert.ok(sockReqs >= 2, "请求 #2 必须命中复用连接");
        onReq2?.(req);
        return;
      }
      if (mode === "headers_then_rst") {
        await readBody(req);
        res.writeHead(200, { "content-type": "text/event-stream" });
        res.flushHeaders?.();
        res.write('data: {"choices":[{"index":0,"delta":{"content":"frame-1-before-rst"}}]}\n\n');
        onReq2?.(req);
        return;
      }
      if (mode === "headers_flushed_then_immediate_rst") {
        await readBody(req);
        res.writeHead(200, { "content-type": "text/event-stream" });
        res.write('data: {"choices":[{"index":0,"delta":{"content":"flushed-then-rst"}}]}\n\n', () => {
          // 响应头 + 首帧刷入内核后立刻撕裂连接（无等待客户端消费）
          req.socket.destroy();
        });
        return;
      }
    });

    try {
      closeOpenAiIngress();
      const ing = await ensureOpenAiIngress({
        id: "openai",
        protocol: "openai",
        baseUrl: up.baseUrl,
        apiKey: "sk-race-test-12345678",
        defaultModel: "gpt-4o",
      });

      // 2a-1: 客户端中止并等待本地 ingress 收到 FIN 后上游同时 RST -> 0 重试（连续 5 轮）
      for (let round = 0; round < 5; round++) {
        mode = "warm";
        const rw = await fetch(`${ing.url}/v1beta/models/gemini:generateContent`, {
          method: "POST",
          headers: { "x-goog-api-key": ing.key, "content-type": "application/json" },
          body: JSON.stringify({ contents: [{ role: "user", parts: [{ text: `warm-${round}` }] }] }),
        });
        assert.equal(rw.status, 200);
        const reqsBefore = up.requests;

        mode = "abort_race";
        const ac = new AbortController();
        const req2Arrived = new Promise((ok) => { onReq2 = ok; });
        const p2 = fetch(`${ing.url}/v1beta/models/gemini:generateContent`, {
          method: "POST",
          headers: { "x-goog-api-key": ing.key, "content-type": "application/json" },
          body: JSON.stringify({ contents: [{ role: "user", parts: [{ text: `race-${round}` }] }] }),
          signal: ac.signal,
        }).catch(() => "aborted");

        const upReq = await req2Arrived;
        // 客户端立即中止，紧接着同轮/微延迟销毁上游复用套接字
        ac.abort();
        await new Promise((r) => setTimeout(r, round === 0 ? 5 : 2));
        upReq.socket.destroy();
        await p2;
        await new Promise((r) => setTimeout(r, 40));
        assert.equal(up.requests, reqsBefore + 1, `round=${round} 客户端中止撞上旧连接断链绝不能向后端发重试请求`);
      }

      // 2a-2: 原生 http.request 同 tick 客户端 destroy() + 上游 socket.destroy() 极限竞态（验证即便同 tick 触发也不得产生幽灵重试）
      for (let round = 0; round < 5; round++) {
        mode = "warm";
        const rw = await fetch(`${ing.url}/v1beta/models/gemini:generateContent`, {
          method: "POST",
          headers: { "x-goog-api-key": ing.key, "content-type": "application/json" },
          body: JSON.stringify({ contents: [{ role: "user", parts: [{ text: `sync-warm-${round}` }] }] }),
        });
        assert.equal(rw.status, 200);
        const reqsBefore = up.requests;

        mode = "abort_race";
        const req2Arrived = new Promise((ok) => { onReq2 = ok; });
        const bodyBytes = Buffer.from(JSON.stringify({ contents: [{ role: "user", parts: [{ text: `sync-race-${round}` }] }] }));
        const clientReq = http.request({
          hostname: "127.0.0.1",
          port: ing.port,
          path: "/v1beta/models/gemini:generateContent",
          method: "POST",
          headers: {
            "x-goog-api-key": ing.key,
            "content-type": "application/json",
            "content-length": bodyBytes.length,
          },
        });
        clientReq.on("error", () => {});
        clientReq.end(bodyBytes);

        const upReq = await req2Arrived;
        // 客户端先关套接字，给内核回环交付 FIN 的极短窗口后立即 RST 上游
        clientReq.destroy();
        await new Promise((r) => setImmediate(r));
        await new Promise((r) => setTimeout(r, 2));
        upReq.socket.destroy();
        await new Promise((r) => setTimeout(r, 50));
        assert.equal(up.requests, reqsBefore + 1, `sync round=${round} 客户端断连 + 上游断链绝不能触发重试`);
      }

      // 2b-1: 响应头 + 首帧已发往客户端后上游 RST -> 绝不重试
      {
        mode = "warm";
        const rw = await fetch(`${ing.url}/v1beta/models/gemini:generateContent`, {
          method: "POST",
          headers: { "x-goog-api-key": ing.key, "content-type": "application/json" },
          body: JSON.stringify({ contents: [{ role: "user", parts: [{ text: "warm-hdr" }] }] }),
        });
        assert.equal(rw.status, 200);
        const reqsBefore = up.requests;

        mode = "headers_then_rst";
        let upReqRef = null;
        const arrived = new Promise((ok) => { onReq2 = (r) => { upReqRef = r; ok(); }; });
        const r2 = await fetch(`${ing.url}/v1beta/models/gemini:streamGenerateContent?alt=sse`, {
          method: "POST",
          headers: { "x-goog-api-key": ing.key, "content-type": "application/json" },
          body: JSON.stringify({ contents: [{ role: "user", parts: [{ text: "hdr-rst" }] }] }),
        });
        await arrived;
        assert.equal(r2.status, 200);
        const reader = r2.body.getReader();
        const first = await reader.read();
        assert.ok(Buffer.from(first.value).toString("utf8").includes("frame-1-before-rst"));
        upReqRef.socket.destroy();
        try {
          while (!(await reader.read()).done) { /* 排空至异常 */ }
        } catch { /* 预期断链 */ }
        await new Promise((r) => setTimeout(r, 60));
        assert.equal(up.requests, reqsBefore + 1, "200 响应头 + 首帧已发出后断链绝不能触发重复 POST");
      }

      // 2b-2: 响应头 + 首帧刷出至传输层后立即 RST（不等客户端读取）-> 绝不重试
      {
        mode = "warm";
        const rw = await fetch(`${ing.url}/v1beta/models/gemini:generateContent`, {
          method: "POST",
          headers: { "x-goog-api-key": ing.key, "content-type": "application/json" },
          body: JSON.stringify({ contents: [{ role: "user", parts: [{ text: "warm-hdr-flush" }] }] }),
        });
        assert.equal(rw.status, 200);
        const reqsBefore = up.requests;

        mode = "headers_flushed_then_immediate_rst";
        const r2 = await fetch(`${ing.url}/v1beta/models/gemini:streamGenerateContent?alt=sse`, {
          method: "POST",
          headers: { "x-goog-api-key": ing.key, "content-type": "application/json" },
          body: JSON.stringify({ contents: [{ role: "user", parts: [{ text: "hdr-flush-rst" }] }] }),
        }).catch(() => null);
        if (r2) await r2.text().catch(() => {});
        await new Promise((r) => setTimeout(r, 60));
        assert.equal(up.requests, reqsBefore + 1, "响应头与首帧刷出后立即断链绝不能触发重复 POST");
      }

      // 2c: 回归 Bug — HTTP 400 降级重试窗口内调用 closeOpenAiIngress() 必须同步中止全部在途请求，
      //     绝不在 closeOpenAiIngress() 返回后再调用 http.request 发幽灵重试或重新创建泄漏的连接池！
      {
        let fbReqs = 0;
        let closedFlag = false;
        let ghostAfterClose = 0;
        let outboundAfterClose = 0;
        let closeTiming = "nextTick";
        const origHttpRequest = http.request;
        http.request = function wrappedHttpRequest(...args) {
          if (closedFlag) outboundAfterClose++;
          return origHttpRequest.apply(this, args);
        };
        const upFb = await startTrackedUpstream(async (req, res) => {
          fbReqs++;
          if (closedFlag && closeTiming !== "setImmediate") ghostAfterClose++;
          await readBody(req);
          if (fbReqs % 2 === 1) {
            res.writeHead(400, { "content-type": "application/json" });
            res.write('{"error":{"message":"use ');
            setTimeout(() => {
              if (res.destroyed || res.writableEnded) return;
              res.end('max_completion_tokens"}}', () => {
                const doClose = () => {
                  closeOpenAiIngress();
                  closedFlag = true;
                };
                if (closeTiming === "sync") doClose();
                else if (closeTiming === "nextTick") process.nextTick(doClose);
                else setImmediate(doClose);
              });
            }, 5);
            return;
          }
          res.writeHead(200, { "content-type": "application/json" });
          res.end(JSON.stringify({ choices: [{ index: 0, message: { role: "assistant", content: "GHOST" }, finish_reason: "stop" }] }));
        });
        try {
          for (const timing of ["sync", "nextTick", "setImmediate"]) {
            closeTiming = timing;
            for (let round = 0; round < 5; round++) {
              fbReqs = 0;
              closedFlag = false;
              const ingFb = await ensureOpenAiIngress({
                id: "openai",
                protocol: "openai",
                baseUrl: upFb.baseUrl,
                apiKey: "sk-close-400-race-1234",
                defaultModel: "gpt-4o",
              });
              await fetch(`${ingFb.url}/v1beta/models/gemini:generateContent`, {
                method: "POST",
                headers: { "x-goog-api-key": ingFb.key, "content-type": "application/json" },
                body: JSON.stringify({ generationConfig: { maxOutputTokens: 256 }, contents: [{ role: "user", parts: [{ text: `fb-race-${timing}-${round}` }] }] }),
              }).catch(() => null);
              await new Promise((r) => setTimeout(r, 25));
            }
          }
          const drainedFb = await waitFor(() => upFb.activeSockets.size === 0, 1500);
          assert.equal(drainedFb, true, `400 关闭竞态后不得有泄漏上游连接，当前=${upFb.activeSockets.size}`);
          assert.equal(outboundAfterClose, 0, `closeOpenAiIngress() 返回后绝不能再调 http.request 发幽灵重试，实际=${outboundAfterClose}`);
          assert.equal(ghostAfterClose, 0, `sync/nextTick 关闭时上游绝不能收到 400 降级幽灵重试，实际=${ghostAfterClose}`);
        } finally {
          http.request = origHttpRequest;
          closeOpenAiIngress();
          await upFb.close();
        }
      }

      assert.deepEqual(unexpected, [], `不得产生未捕获异常: ${unexpected.map((e) => `${e.kind}:${e.err?.message || e.err}`).join("; ")}`);
    } finally {
      closeOpenAiIngress();
      await up.close();
    }
  });
});

// ── 3. 16-Way Chaos Storm + Mid-Flight Teardown ────────────────────────────
test("16 路混沌风暴（64 请求混合 JSON/SSE + 30% 复用连接随机重置 + 1-15ms 抖动 + 中途销毁连接池与关闭 ingress）", async () => {
  await withProcessErrorGuard(async (unexpected) => {
    // 确定性伪随机，避免偶发飘红
    let seed = 0x5eed1234;
    const rand = () => {
      seed = (Math.imul(seed, 1664525) + 1013904223) >>> 0;
      return seed / 0x100000000;
    };

    let teardownTriggered = false;
    let closeTriggered = false;
    let postCloseReqCount = 0;
    let onHalfway = null;
    let onClosePhase = null;
    let droppedReused = 0;

    const up = await startTrackedUpstream(async (req, res, { reqIndex, sockReqs }) => {
      if (closeTriggered) postCloseReqCount++;
      const raw = await readBody(req).catch(() => "");
      let body = null;
      try { body = JSON.parse(raw); } catch { /* 忽略半截请求 */ }
      const tag = String(body?.messages?.at(-1)?.content || "unknown");

      // 30% 概率在复用连接响应头之前随机销毁套接字
      if (sockReqs > 1 && rand() < 0.30) {
        droppedReused++;
        req.socket.destroy();
        return;
      }

      const delayMs = 1 + Math.floor(rand() * 15);
      await new Promise((r) => setTimeout(r, delayMs));
      if (res.destroyed || res.writableEnded) return;

      if (!teardownTriggered && reqIndex >= 20) {
        teardownTriggered = true;
        onHalfway?.();
      }
      if (!closeTriggered && reqIndex >= 44) {
        closeTriggered = true;
        onClosePhase?.();
      }

      if (body?.stream) {
        res.writeHead(200, { "content-type": "text/event-stream" });
        res.write(`data: {"choices":[{"index":0,"delta":{"content":"SSE:${tag}"},"finish_reason":"stop"}]}\n\ndata: [DONE]\n\n`);
        res.end();
      } else {
        res.writeHead(200, { "content-type": "application/json" });
        res.end(JSON.stringify({
          choices: [{ index: 0, message: { role: "assistant", content: `JSON:${tag}` }, finish_reason: "stop" }],
        }));
      }
    });

    try {
      closeOpenAiIngress();
      const ing = await ensureOpenAiIngress({
        id: "openai",
        protocol: "openai",
        baseUrl: up.baseUrl,
        apiKey: "sk-chaos-storm-12345678",
        defaultModel: "gpt-4o",
        maxConcurrency: 16,
      });

      onHalfway = () => { destroyUpstreamAgents(); };
      onClosePhase = () => { closeOpenAiIngress(); };

      const WORKERS = 16;
      const PER_WORKER = 4; // 共 64 请求
      let okCount = 0;
      let errCount = 0;

      const workerTasks = Array.from({ length: WORKERS }, (_, w) => (async () => {
        for (let k = 0; k < PER_WORKER; k++) {
          const isStream = (w + k) % 2 === 1;
          const nonce = `W${w}-K${k}-${crypto.randomBytes(4).toString("hex")}`;
          const op = isStream ? "streamGenerateContent?alt=sse" : "generateContent";
          try {
            const r = await fetch(`${ing.url}/v1beta/models/gemini:${op}`, {
              method: "POST",
              headers: { "x-goog-api-key": ing.key, "content-type": "application/json" },
              body: JSON.stringify({ contents: [{ role: "user", parts: [{ text: nonce }] }] }),
            });
            if (r.status === 200) {
              if (isStream) {
                const txt = await r.text();
                const frames = txt
                  .split(/\r?\n\r?\n/)
                  .map((s) => s.trim())
                  .filter((s) => s.startsWith("data:"))
                  .map((s) => JSON.parse(s.slice(5).trim()));
                const merged = frames
                  .flatMap((f) => f.candidates?.[0]?.content?.parts || [])
                  .map((p) => p.text || "")
                  .join("");
                assert.equal(merged, `SSE:${nonce}`, `16路并发 SSE 串台！期望 SSE:${nonce} 实际 ${merged}`);
              } else {
                const j = await r.json();
                const text = j.candidates?.[0]?.content?.parts?.[0]?.text;
                assert.equal(text, `JSON:${nonce}`, `16路并发 JSON 串台！期望 JSON:${nonce} 实际 ${text}`);
              }
              okCount++;
            } else {
              await r.text().catch(() => {});
              errCount++;
            }
          } catch {
            errCount++;
          }
        }
      })());

      await Promise.all(workerTasks);
      assert.equal(okCount + errCount, 64, "全部 64 路请求必须全部终结，不得挂死");
      assert.ok(okCount >= 20, `关闭前应至少有 20 个请求成功，实际 ${okCount}`);
      assert.ok(droppedReused >= 1, "风暴期间应真实命中至少 1 次复用连接重置");

      // 确保 closeOpenAiIngress 已执行，并记录关闭稳定后不再有幽灵重试，且全部上游套接字归零
      closeOpenAiIngress();
      const settledReqs = up.requests;
      const drained = await waitFor(() => up.activeSockets.size === 0, 2000);
      assert.equal(drained, true, `closeOpenAiIngress() 后不得有悬空上游套接字残留，当前残留=${up.activeSockets.size}`);
      await new Promise((r) => setTimeout(r, 120));
      assert.equal(up.requests, settledReqs, `closeOpenAiIngress() 稳定后不得出现幽灵重试（postClose=${postCloseReqCount}）`);
      assert.equal(Object.keys(http.globalAgent.freeSockets).length, 0);
      assert.deepEqual(unexpected, [], `16路风暴绝不能触发未捕获异常: ${unexpected.map((e) => `${e.kind}:${e.err?.message || e.err}`).join("; ")}`);
    } finally {
      closeOpenAiIngress();
      await up.close();
    }
  });
});

// ── 4. Event-Loop Clean Exit Check (< 1s) ──────────────────────────────────
function runNodeChild(code, env) {
  return new Promise((resolve, reject) => {
    const t0 = Date.now();
    const child = spawn(process.execPath, ["--input-type=module", "-e", code], {
      env,
      stdio: ["ignore", "pipe", "pipe"],
    });
    let out = "", err = "";
    child.stdout.on("data", (d) => { out += d; });
    child.stderr.on("data", (d) => { err += d; });
    const killer = setTimeout(() => {
      try { child.kill("SIGKILL"); } catch {}
      reject(new Error(`child process hung > 5000ms\nstdout=${out}\nstderr=${err}`));
    }, 5000);
    child.on("error", (e) => { clearTimeout(killer); reject(e); });
    child.on("exit", (exitCode, signal) => {
      clearTimeout(killer);
      resolve({ exitCode, signal, elapsedMs: Date.now() - t0, out, err });
    });
  });
}

test("事件循环干净退出：关闭 ingress/销毁连接池以及仅靠 free-socket unref 均在 <1s 内退出（不挂满 15s keep-alive）", async () => {
  const modUrl = new URL("../gw/openaicompat.mjs", import.meta.url).href;
  const editionUrl = new URL("../gw/edition.mjs", import.meta.url).href;
  const childTmp = fs.mkdtempSync(path.join(tmpHome, "exit-child-"));
  const childEnv = {
    ...process.env,
    CCAPP_TEST: "1",
    CCAPP_HOME: childTmp,
    CCAPP_WORKSPACE: childTmp,
  };

  // Subcase 4a: 显式 closeOpenAiIngress() + destroyUpstreamAgents()
  const scriptExplicit = `
    import http from "node:http";
    import assert from "node:assert/strict";
    import { _setSealed } from ${JSON.stringify(editionUrl)};
    _setSealed(false);
    import { ensureOpenAiIngress, closeOpenAiIngress, destroyUpstreamAgents } from ${JSON.stringify(modUrl)};
    let conns = 0;
    const up = http.createServer((req, res) => {
      req.resume();
      req.on("end", () => {
        res.writeHead(200, { "content-type": "application/json" });
        res.end(JSON.stringify({ choices: [{ index: 0, message: { role: "assistant", content: "ok" }, finish_reason: "stop" }] }));
      });
    });
    up.on("connection", () => { conns++; });
    await new Promise((ok) => up.listen(0, "127.0.0.1", ok));
    const { port } = up.address();
    const ing = await ensureOpenAiIngress({ id: "openai", protocol: "openai", baseUrl: \`http://127.0.0.1:\${port}/v1\`, apiKey: "sk-exit-12345678", defaultModel: "gpt-4o" });
    for (let i = 0; i < 2; i++) {
      const r = await fetch(\`\${ing.url}/v1beta/models/gemini:generateContent\`, {
        method: "POST",
        headers: { "x-goog-api-key": ing.key, "content-type": "application/json" },
        body: JSON.stringify({ contents: [{ role: "user", parts: [{ text: "hi" }] }] }),
      });
      assert.equal(r.status, 200);
      await r.json();
    }
    assert.equal(conns, 1);
    console.log("READY:" + Date.now());
    closeOpenAiIngress();
    destroyUpstreamAgents();
    await new Promise((ok) => up.close(ok));
    console.log("EXPLICIT_OK");
  `;
  const r1 = await runNodeChild(scriptExplicit, childEnv);
  assert.equal(r1.exitCode, 0, `4a 子进程应正常退出，stderr=${r1.err}`);
  assert.ok(r1.out.includes("EXPLICIT_OK"));
  const ready1 = Number(/READY:(\d+)/.exec(r1.out)?.[1] || 0);
  const drain1 = Date.now() - ready1;
  assert.ok(ready1 > 0 && drain1 < 1000, `4a 关闭后事件循环退出应 < 1000ms，实测 drain=${drain1}ms total=${r1.elapsedMs}ms`);

  // Subcase 4b: 不调 destroyUpstreamAgents()，验证连接池空闲套接字自动 unref() 不阻塞 Node 进程退出
  const scriptUnref = `
    import http from "node:http";
    import assert from "node:assert/strict";
    import { _setSealed } from ${JSON.stringify(editionUrl)};
    _setSealed(false);
    import { ensureOpenAiIngress } from ${JSON.stringify(modUrl)};
    let conns = 0;
    const up = http.createServer((req, res) => {
      req.resume();
      req.on("end", () => {
        res.writeHead(200, { "content-type": "application/json" });
        res.end(JSON.stringify({ choices: [{ index: 0, message: { role: "assistant", content: "ok" }, finish_reason: "stop" }] }));
      });
    });
    up.keepAliveTimeout = 30_000;
    up.on("connection", (s) => { conns++; s.unref(); });
    await new Promise((ok) => up.listen(0, "127.0.0.1", ok));
    up.unref();
    const { port } = up.address();
    const ing = await ensureOpenAiIngress({ id: "openai", protocol: "openai", baseUrl: \`http://127.0.0.1:\${port}/v1\`, apiKey: "sk-unref-12345678", defaultModel: "gpt-4o" });
    for (let i = 0; i < 2; i++) {
      const r = await fetch(\`\${ing.url}/v1beta/models/gemini:generateContent\`, {
        method: "POST",
        headers: { "x-goog-api-key": ing.key, "content-type": "application/json" },
        body: JSON.stringify({ contents: [{ role: "user", parts: [{ text: "hi" }] }] }),
      });
      assert.equal(r.status, 200);
      await r.json();
    }
    assert.equal(conns, 1);
    console.log("READY:" + Date.now());
    // 只关闭本地 ingress 监听（不调用 destroyUpstreamAgents），测试上游空闲 keep-alive 套接字已 unref
    ing.server.close();
    ing.server.closeAllConnections?.();
    console.log("UNREF_OK");
  `;
  const r2 = await runNodeChild(scriptUnref, childEnv);
  assert.equal(r2.exitCode, 0, `4b 子进程应靠 free-socket unref 正常退出，stderr=${r2.err}`);
  assert.ok(r2.out.includes("UNREF_OK"));
  const ready2 = Number(/READY:(\d+)/.exec(r2.out)?.[1] || 0);
  const drain2 = Date.now() - ready2;
  assert.ok(ready2 > 0 && drain2 < 1000, `4b 关闭后退出应 < 1000ms（绝不挂满 15s keepAlive），实测 drain=${drain2}ms total=${r2.elapsedMs}ms`);
});
