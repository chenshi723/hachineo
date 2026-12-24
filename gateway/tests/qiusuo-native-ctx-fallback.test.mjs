import test from "node:test";
import assert from "node:assert/strict";
import fs from "node:fs";
import path from "node:path";
import { EventEmitter } from "node:events";
import { Readable } from "node:stream";

import { CFG, PATHS } from "../gw/config.mjs";
import { bindBusQueuePort } from "../gw/bus.mjs";
import { buildNativeSessionPage, routeNative } from "../gw/native.mjs";
bindBusQueuePort({ flushPending: () => {}, replayableRuns: () => [], snapshot: () => ({ runs: [], queue: [] }) });

function makeMockRes() {
  const ee = new EventEmitter();
  let status = 200;
  let headers = {};
  const chunks = [];
  return Object.assign(ee, {
    destroyed: false,
    writableEnded: false,
    writableLength: 0,
    socket: { setNoDelay() {} },
    writeHead(code, h = {}) { status = code; headers = h; },
    setHeader(k, v) { headers[k.toLowerCase()] = v; },
    write(chunk) { chunks.push(Buffer.isBuffer(chunk) ? chunk.toString("utf8") : String(chunk)); return true; },
    end(chunk) {
      if (chunk) this.write(chunk);
      this.writableEnded = true;
      ee.emit("close");
    },
    destroy() { this.destroyed = true; ee.emit("close"); },
    get statusCode() { return status; },
    json() { return JSON.parse(chunks.join("")); },
  });
}

function makeMockReq(method, urlPath) {
  const req = Readable.from([]);
  req.method = method;
  req.url = urlPath;
  req.headers = {};
  return req;
}

test("native.mjs buildNativeSessionPage：当最新页未扫到 usage（contextTokens 为 null）时回退 latestContextTokens(file)", async () => {
  const projDir = path.join(PATHS.projects, "test-native-ctx-fallback");
  fs.mkdirSync(projDir, { recursive: true });
  const sid = "native-ctx-fallback-1";
  const file = path.join(projDir, `${sid}.jsonl`);

  const lines = [];
  lines.push(JSON.stringify({
    type: "user",
    uuid: "u-init",
    cwd: CFG.workspace,
    message: { role: "user", content: "初始问题" },
  }));
  lines.push(JSON.stringify({
    type: "assistant",
    uuid: "a-with-usage",
    message: {
      role: "assistant",
      id: "msg_usage_1",
      content: [{ type: "text", text: "带用量的回复" }],
      usage: { context_tokens: 31415 },
    },
  }));
  // 尾部连续追加 25 条无 usage 的 user/tool_result 轮次，使 readSessionPage(limit=12) 在最新页扫不到 a-with-usage
  for (let i = 0; i < 25; i++) {
    lines.push(JSON.stringify({
      type: "user",
      uuid: `u-tail-${i}`,
      cwd: CFG.workspace,
      message: { role: "user", content: `无用量尾部消息 ${i}` },
    }));
    lines.push(JSON.stringify({
      type: "assistant",
      uuid: `a-tail-${i}`,
      message: { role: "assistant", content: [{ type: "text", text: `无用量尾部回复 ${i}` }] },
    }));
  }
  fs.writeFileSync(file, lines.join("\n") + "\n");

  try {
    // limit=20 -> itemLimit = ceil(20/3) = 12，只覆盖尾部几条无 usage 消息，必须回退 latestContextTokens 命中 31415
    const latest = await buildNativeSessionPage(file, {
      id: sid,
      title: "回退测试",
      cwd: CFG.workspace,
      blockBudget: 20,
    });
    assert.equal(latest.contextTokens, 31415, "最新页应通过 latestContextTokens 回退返回 31415");
    assert.equal(latest.hasMore, true);

    // 经路由层 GET /api/native/session/:id 验证同样返回 31415，且 ?before= 历史翻页仍不返回 contextTokens
    const rq = makeMockReq("GET", `/api/native/session/${sid}?limit=20`);
    const rs = makeMockRes();
    await routeNative(rq, rs, new URL(`http://127.0.0.1/api/native/session/${sid}?limit=20`), `/api/native/session/${sid}`);
    assert.equal(rs.statusCode, 200);
    const body = rs.json();
    assert.equal(body.contextTokens, 31415);

    const rqOld = makeMockReq("GET", `/api/native/session/${sid}?before=${encodeURIComponent(body.cursor)}&limit=20`);
    const rsOld = makeMockRes();
    await routeNative(rqOld, rsOld, new URL(`http://127.0.0.1/api/native/session/${sid}?before=${encodeURIComponent(body.cursor)}&limit=20`), `/api/native/session/${sid}`);
    assert.equal(rsOld.statusCode, 200);
    assert.equal(Object.hasOwn(rsOld.json(), "contextTokens"), false, "历史翻页不得返回 contextTokens");
  } finally {
    fs.rmSync(file, { force: true });
    fs.rmSync(projDir, { recursive: true, force: true });
  }
});

test("native.mjs buildNativeSessionPage：当尾部 compact_boundary postTokens=0 时回退 latestContextTokens 不崩溃且返回 0", async () => {
  const projDir = path.join(PATHS.projects, "test-native-ctx-zero");
  fs.mkdirSync(projDir, { recursive: true });
  const sid = "native-ctx-zero-1";
  const file = path.join(projDir, `${sid}.jsonl`);

  const lines = [
    JSON.stringify({ type: "user", uuid: "u-z1", cwd: CFG.workspace, message: { role: "user", content: "q" } }),
    JSON.stringify({ type: "system", subtype: "compact_boundary", uuid: "cb-z1", compactMetadata: { postTokens: 0 } }),
  ];
  fs.writeFileSync(file, lines.join("\n") + "\n");

  try {
    const latest = await buildNativeSessionPage(file, {
      id: sid,
      title: "零边界测试",
      cwd: CFG.workspace,
      blockBudget: 20,
    });
    assert.equal(latest.contextTokens, 0, "postTokens=0 时应合法返回 0");
  } finally {
    fs.rmSync(file, { force: true });
    fs.rmSync(projDir, { recursive: true, force: true });
  }
});
