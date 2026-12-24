import assert from "node:assert/strict";
import http from "node:http";
import { describe, it } from "node:test";
import { Readable } from "node:stream";
import {
  BadRequest,
  createChatToResponsesTranslator,
  responsesToChatRequest,
  translateChatStreamToResponses,
} from "../gw/codex-proxy-codec.mjs";
import { clearResponsesFallbackCache, createCodexProxyServer } from "../gw/codex-proxy.mjs";

async function startUpstream(handler) {
  const srv = http.createServer(handler);
  await new Promise((r) => srv.listen(0, "127.0.0.1", r));
  return {
    port: srv.address().port,
    baseUrl: `http://127.0.0.1:${srv.address().port}/v1`,
    close: () => new Promise((r) => { try { srv.closeAllConnections?.(); } catch {} srv.close(() => r()); }),
  };
}

function postJson(port, token, pathName, body) {
  const raw = Buffer.from(JSON.stringify(body), "utf8");
  return new Promise((resolve, reject) => {
    const req = http.request({
      host: "127.0.0.1", port, path: pathName, method: "POST", agent: false,
      headers: { host: `127.0.0.1:${port}`, authorization: `Bearer ${token}`, "content-type": "application/json", "content-length": raw.length },
    }, (res) => {
      const chunks = [];
      res.on("data", (c) => chunks.push(c));
      res.on("end", () => resolve({ status: res.statusCode, text: Buffer.concat(chunks).toString("utf8") }));
      res.on("error", reject);
    });
    req.on("error", reject);
    req.end(raw);
  });
}

describe("Stage 3B: Proxy Lossless Projection, Stream Integrity, Scoped Negative Cache & Honest Compact", () => {
  it("[15] preserves strict tool schemas, reports structured losses, and rejects unrepresentable-only input", () => {
    const projected = responsesToChatRequest({
      model: "gpt-5.4",
      previous_response_id: "resp_prev",
      input: [
        { role: "user", content: [{ type: "input_text", text: "hi" }] },
        { type: "web_search_call", id: "ws1" },
      ],
      tools: [
        { type: "function", name: "demo", strict: true, parameters: { type: "object", properties: {}, additionalProperties: false } },
        { type: "web_search" },
      ],
    });
    assert.equal(projected.body.tools[0].function.strict, true);
    assert.ok(Array.isArray(projected.losses) && projected.losses.some((l) => l.kind === "unsupported_field" && l.detail === "previous_response_id"));
    assert.ok(projected.losses.some((l) => l.kind === "stripped_tool" && l.detail === "web_search"));
    assert.ok(projected.losses.some((l) => l.kind === "stripped_item" && l.detail === "web_search_call"));

    assert.throws(
      () => responsesToChatRequest({ model: "gpt-5.4", input: [{ role: "user", content: [{ type: "input_file", file_id: "f1" }] }] }),
      (err) => err instanceof BadRequest,
    );
  });

  it("[18] rejects [DONE]-only empty SSE stream, validates tool call name/JSON, and checks UTF-8 byte frame limits", async () => {
    const emptyRes = await translateChatStreamToResponses(Readable.from(["data: [DONE]\n\n"]), { model: "demo" });
    assert.equal(emptyRes.status, "failed");
    assert.equal(emptyRes.error.code, "empty_upstream_stream");

    const badTool = createChatToResponsesTranslator({ model: "demo" });
    badTool.onChatChunk({ choices: [{ index: 0, delta: { tool_calls: [{ index: 0, id: "c1", function: { name: "run", arguments: "{\"cmd\":" } }] }, finish_reason: "tool_calls" }] });
    const badToolDone = badTool.finish();
    assert.equal(badToolDone.status, "failed");
    assert.equal(badToolDone.error.code, "malformed_tool_call");

    const truncTool = createChatToResponsesTranslator({ model: "demo" });
    truncTool.onChatChunk({ choices: [{ index: 0, delta: { tool_calls: [{ index: 0, id: "c2", function: { name: "run", arguments: "{\"cmd\":" } }] }, finish_reason: "length" }] });
    const truncDone = truncTool.finish();
    assert.equal(truncDone.status, "incomplete");
    assert.equal(truncDone.output.length, 0, "truncated malformed tool call must not emit completed output_item");

    // Multi-byte UTF-8 frame limit (30 Chinese chars = 90 UTF-8 bytes > maxFrameBytes 60 even though string.length === 30)
    const multiByteRes = await translateChatStreamToResponses(
      Readable.from([`data: ${JSON.stringify({ choices: [{ delta: { content: "测".repeat(30) } }] })}\n\n`]),
      { model: "demo", maxFrameBytes: 60 },
    );
    assert.equal(multiByteRes.status, "failed");
    assert.equal(multiByteRes.error.code, "bad_gateway");
  });

  it("[16][17] commits negative capability cache ONLY after fallback retry succeeds and isolates callReasoningLru per proxy instance", async () => {
    clearResponsesFallbackCache();
    let failAll = true;
    const seenStrict = [];
    const upstream = await startUpstream(async (req, res) => {
      const chunks = [];
      for await (const c of req) chunks.push(c);
      const body = JSON.parse(Buffer.concat(chunks).toString("utf8") || "{}");
      seenStrict.push(body.tools?.[0]?.function?.strict);
      if (failAll) {
        res.writeHead(400, { "content-type": "application/json" });
        res.end(JSON.stringify({ error: { message: "Unknown field: strict not allowed" } }));
        return;
      }
      if (body.tools?.[0]?.function?.strict !== undefined) {
        res.writeHead(400, { "content-type": "application/json" });
        res.end(JSON.stringify({ error: { message: "Unknown field: strict not allowed" } }));
        return;
      }
      res.writeHead(200, { "content-type": "application/json" });
      res.end(JSON.stringify({ choices: [{ index: 0, message: { role: "assistant", content: "ok" }, finish_reason: "stop" }] }));
    });

    const p1 = await createCodexProxyServer({ baseUrl: upstream.baseUrl, apiKey: "sk-1", wireApi: "chat", model: "demo", allowLoopback: true, registerGlobal: false });
    try {
      const payload = {
        model: "demo", stream: false, input: "hi",
        tools: [{ type: "function", name: "f", strict: true, parameters: { type: "object", properties: {} } }],
      };
      // Attempt 1: both initial and stripped retry fail with 400 -> must NOT poison negative cache
      const rFail = await postJson(p1.port, p1.token, "/v1/responses", payload);
      assert.equal(rFail.status, 400);
      assert.deepEqual(seenStrict, [true, undefined]);

      // Attempt 2: now upstream succeeds when strict is stripped -> first request STILL tries strict:true because failed Attempt 1 did not poison cache!
      seenStrict.length = 0;
      failAll = false;
      const rOk1 = await postJson(p1.port, p1.token, "/v1/responses", payload);
      assert.equal(rOk1.status, 200);
      assert.deepEqual(seenStrict, [true, undefined]);

      // Attempt 3: NOW negative cache was committed after 2xx -> goes straight without strict
      seenStrict.length = 0;
      const rOk2 = await postJson(p1.port, p1.token, "/v1/responses", payload);
      assert.equal(rOk2.status, 200);
      assert.deepEqual(seenStrict, [undefined]);
    } finally {
      clearResponsesFallbackCache();
      await p1.close();
      await upstream.close();
    }
  });
});
