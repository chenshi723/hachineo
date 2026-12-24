// 批量回收分开报「正在生成」和「已经不在了」（#176）
import "../gw/config.mjs";
import { test, after } from "node:test";
import assert from "node:assert/strict";
import fs from "node:fs";
import http from "node:http";
import path from "node:path";
import crypto from "node:crypto";
import { CFG } from "../gw/config.mjs";
import { NEXT } from "../gw/http.mjs";
import { bindAgyEnginePorts } from "../gw/engine-agy-adapter.mjs";
bindAgyEnginePorts();

test("批量回收：正在生成的进 busy，已经不在的只进 failed", async () => {
  const { routeSessions } = await import("../gw/sessions.mjs");
  const proj = path.join(CFG.home, ".claude", "projects", "-i176");
  fs.mkdirSync(proj, { recursive: true });
  const sid = crypto.randomUUID();
  fs.writeFileSync(path.join(proj, sid + ".jsonl"), JSON.stringify({ type: "user", sessionId: sid, uuid: crypto.randomUUID(), message: { role: "user", content: "hi" } }) + "\n");
  const srv = http.createServer(async (req, res) => { const u = new URL(req.url, "http://x"); if ((await routeSessions(req, res, u, u.pathname)) === NEXT) res.writeHead(404).end(); });
  await new Promise((ok) => srv.listen(0, "127.0.0.1", ok)); after(() => srv.close());
  const gone = crypto.randomUUID();
  const r = await (await fetch(`http://127.0.0.1:${srv.address().port}/api/sessions/trash`, { method: "POST", body: JSON.stringify({ ids: [sid, gone] }) })).json();
  assert.deepEqual(r.done, [sid]);
  assert.deepEqual(r.failed, [gone]);
  assert.deepEqual(r.busy, []);
});
