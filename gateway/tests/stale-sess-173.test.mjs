// 会话进了回收站之后各处的旧引用（#173）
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

const { PROJECTS } = await import("../gw/projects.mjs");
const { setInterrupted } = await import("../gw/queue.mjs");
const { trashSession } = await import("../gw/sessionops.mjs");
const { routeNative } = await import("../gw/native.mjs");
const { routeSessions } = await import("../gw/sessions.mjs");
const bus = await import("../gw/bus.mjs");

const route = (...fns) => http.createServer(async (req, res) => { const u = new URL(req.url, "http://x"); for (const fn of fns) if ((await fn(req, res, u, u.pathname)) !== NEXT) return; res.writeHead(404).end(); });
const srvH = route(routeNative, routeSessions);
await new Promise((ok) => srvH.listen(0, "127.0.0.1", ok));
after(() => { srvH.close(); });
const url = (s, p) => `http://127.0.0.1:${s.address().port}${p}`;

const proj = path.join(CFG.home, ".claude", "projects", "-i173");
fs.mkdirSync(proj, { recursive: true });
const session = () => {
  const sid = crypto.randomUUID();
  fs.writeFileSync(path.join(proj, sid + ".jsonl"), JSON.stringify({ type: "user", sessionId: sid, uuid: crypto.randomUUID(), message: { role: "user", content: "hi" } }) + "\n");
  return sid;
};
const dir = path.join(CFG.workspace, "i173");
fs.mkdirSync(dir, { recursive: true });
PROJECTS.push({ id: "i173p", name: "i173", path: dir, model: "", effort: "", perm: "", provider: "" });
after(() => {
  const i = PROJECTS.findIndex((p) => p.id === "i173p"); if (i >= 0) PROJECTS.splice(i, 1);
  setInterrupted([]);
});

test("回收会话：清掉它的中断记录、广播 session_gone；打开它回 404 并说在回收站", async () => {
  const sid = session(), keep = session();
  setInterrupted([{ id: "r1", sessionId: sid, text: "x", at: 1 }, { id: "r2", sessionId: keep, text: "y", at: 2 }, { id: "r3", sessionId: null, text: "z", at: 3 }]);
  const seen = [];
  const off = bus.onPublish((e) => seen.push(e));
  assert.equal(trashSession(sid).ok, true);
  off();
  assert.ok(seen.some((e) => e.type === "session_gone" && e.id === sid), "界面要收到 session_gone");
  const { INTERRUPTED: now } = await import("../gw/queue.mjs");
  assert.deepEqual(now.map((e) => e.id), ["r2", "r3"]);
  const r = await fetch(url(srvH, "/api/native/session/" + sid));
  assert.equal(r.status, 404);
  assert.equal((await r.json()).trashed, true);
  const r2 = await (await fetch(url(srvH, "/api/native/session/" + crypto.randomUUID()))).json();
  assert.equal(r2.trashed, false);
});

test("会话列表默认最近 150 个，limit 逐次加大能看到更早的；limit 夹在 150–5000（#178-3 后续）", async () => {
  for (let i = 0; i < 160; i++) session();
  const get = async (q) => (await fetch(url(srvH, "/api/sessions" + q))).json();
  const plain = (r) => r.sessions.filter((s) => !s.pinned).length;
  const d = await get("");
  assert.ok(d.total >= 160);
  assert.equal(plain(d), 150, "默认只给最近 150 个");
  assert.equal(plain(await get("?limit=10")), 150, "太小按 150");
  const all = await get("?limit=" + (d.total + 50));
  assert.equal(all.sessions.length, all.total, "够大就全给");
  assert.equal(plain(await get("?limit=300")), Math.min(300, d.total));
  assert.equal(plain(await get("?limit=abc")), 150);
});
