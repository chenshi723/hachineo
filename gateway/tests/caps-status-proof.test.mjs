// /api/status 引擎标识契约测试（开源版绝不返回 bgProof）
import "../gw/config.mjs";
import { test } from "node:test";
import assert from "node:assert/strict";
import { routeCaps } from "../gw/caps.mjs";

function fakeRes() {
  const r = {
    code: 0,
    body: null,
    writeHead(c) { r.code = c; },
    end(b) { r.body = b ? JSON.parse(String(b)) : null; },
  };
  return r;
}

test("/api/status：返回明确 engine 字段，且即使带 bg_chal 也绝不返回 bgProof", async () => {
  const prevEngine = process.env.CCAPP_ENGINE;
  try {
    delete process.env.CCAPP_ENGINE;
    const rAgy = fakeRes();
    await routeCaps({ method: "GET", headers: {} }, rAgy, new URL("http://x/api/status?bg_chal=" + "a".repeat(32)), "/api/status");
    assert.equal(rAgy.code, 200);
    assert.equal(rAgy.body.engine, "antigravity");
    assert.equal("bgProof" in rAgy.body, false);

    process.env.CCAPP_ENGINE = "codex";
    const rCodex = fakeRes();
    await routeCaps({ method: "GET", headers: {} }, rCodex, new URL("http://x/api/status?bg_chal=" + "b".repeat(32)), "/api/status");
    assert.equal(rCodex.code, 200);
    assert.equal(rCodex.body.engine, "codex");
    assert.equal("bgProof" in rCodex.body, false);
  } finally {
    if (prevEngine === undefined) delete process.env.CCAPP_ENGINE;
    else process.env.CCAPP_ENGINE = prevEngine;
  }
});
