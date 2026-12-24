// v0.6.2 审查 #122：写盘失败回滚、/model 等清单期间换家的竞态
import "../gw/config.mjs";
import { test, after } from "node:test";
import assert from "node:assert/strict";
import fs from "node:fs";
import http from "node:http";
import path from "node:path";
import crypto from "node:crypto";
import { NEXT } from "../gw/http.mjs";
import { PATHS } from "../gw/config.mjs";
import { routeProviders, providerById } from "../gw/providers.mjs";
import { routeProjects } from "../gw/projects.mjs";
import { effectiveModel, sessModel, setSessModel } from "../gw/sessmodel.mjs";
import { handleLocalCommand } from "../gw/modelcmd.mjs";

async function serve(...routes) {
  const srv = http.createServer(async (req, res) => {
    const u = new URL(req.url, "http://x");
    try {
      for (const r of routes) if ((await r(req, res, u, u.pathname)) !== NEXT) return;
      res.writeHead(404).end();
    } catch (e) {
      if (!res.headersSent) res.writeHead(500, { "content-type": "application/json" });
      res.end(JSON.stringify({ error: e.message }));
    }
  });
  await new Promise((ok) => srv.listen(0, "127.0.0.1", ok));
  after(() => srv.close());
  return (p, init) => fetch(`http://127.0.0.1:${srv.address().port}${p}`, init);
}
const go = await serve(routeProviders, routeProjects);
const post = async (p, b, method = "POST") => (await go(p, { method, body: JSON.stringify(b) })).json();

test("保存/清密写盘失败：内存回滚，之后保存别的接口不会把失败的改动带提交（#122-5）", async () => {
  const a = await post("/api/providers/save", { id: "gemini-custom", baseUrl: "https://a122d.example.invalid", apiKey: "fixture-only", defaultModel: "gemini-3.8-flash" });
  assert.equal(a.ok, true, JSON.stringify(a));
  const orig = fs.renameSync;
  let failed = false;
  fs.renameSync = (from, to) => {
    if (!failed && String(to).endsWith("ccapp-providers.json")) { failed = true; const e = new Error("EIO: injected"); e.code = "EIO"; throw e; }
    return orig(from, to);
  };
  let r1;
  try { r1 = await post("/api/providers/save", { id: "gemini-custom", clearKey: true }); }
  finally { fs.renameSync = orig; }
  assert.ok(r1.error, "写盘失败要明确报错");
  assert.equal(!!providerById("gemini-custom").apiKey, true, "失败后内存里的原始表要回滚，Key 还在");
  // 之后保存一个无关接口：整表落盘时不能把这次没成功的清空顺手兑现
  const c = await post("/api/providers/save", { id: "gemini-key", apiKey: "fixture-key-2" });
  assert.equal(c.ok, true, JSON.stringify(c));
  const list = await (await go("/api/providers")).json();
  assert.equal(list.providers.find((p) => p.id === "gemini-custom")?.hasKey, true, "失败的清密不能在下一次保存时被带提交");
  assert.equal((await post("/api/providers/save", { id: "gemini-custom", clearKey: true })).ok, true, "原始表已回滚，重试仍可清密");
  await post("/api/providers/save", { id: "gemini-key", clearKey: true });
});

test("/model 等清单时项目接口换了：不把旧接口的型号写进新接口（#122-2）", async () => {
  let release, hit;
  const gotHit = new Promise((yes) => { hit = yes; });
  const models = http.createServer((req, res) => {
    release = () => res.end(JSON.stringify({ models: [{ name: "models/a2", inputTokenLimit: 131072 }] }));
    hit();
  });
  await new Promise((ok) => models.listen(0, "127.0.0.1", ok));
  after(() => models.close());
  const base = `http://127.0.0.1:${models.address().port}`;
  const a = await post("/api/providers/save", { id: "gemini-custom", baseUrl: base, modelsUrl: base + "/v1beta/models", defaultModel: "a1", apiKey: "fixture-only" });
  assert.equal(a.ok, true, JSON.stringify(a));
  const dir = fs.mkdtempSync(path.join(process.env.CCAPP_WORKSPACE, "p122m-"));
  const proj = (await post("/api/projects", { name: "p122m", mode: "dir", path: dir })).project;
  await post("/api/projects/" + proj.id, { provider: "gemini-custom", model: "a1" }, "PATCH");
  const sid = crypto.randomUUID(), sdir = path.join(PATHS.projects, "-p122m");
  fs.mkdirSync(sdir, { recursive: true });
  fs.writeFileSync(path.join(sdir, sid + ".jsonl"), JSON.stringify({ type: "user", uuid: crypto.randomUUID(), sessionId: sid, cwd: dir, message: { role: "user", content: "hi" } }) + "\n");
  assert.equal(effectiveModel(sid).provider, "gemini-custom");
  let out = "";
  const p = handleLocalCommand("model", "a2", (t) => { out = t; }, sid);
  await gotHit;   // 命令已经拿到 gemini-custom 的清单请求，正等着它回来
  await post("/api/projects/" + proj.id, { provider: "gemini-key", model: "gemini-3.8-flash" }, "PATCH");
  release();
  await p;
  assert.match(out, /没改成/);
  assert.equal(sessModel(sid), null, "不能把旧接口的型号写进切换后的那家");
  await post("/api/providers/save", { id: "gemini-custom", clearKey: true });
});

test("/model 等清单时同一家里型号被会话面板改了：旧命令不盖掉后来的选择（#122-2 复核）", async () => {
  let release, hit;
  const gotHit = new Promise((yes) => { hit = yes; });
  const models = http.createServer((req, res) => {
    release = () => res.end(JSON.stringify({ models: [{ name: "models/b2", inputTokenLimit: 131072 }, { name: "models/b3", inputTokenLimit: 131072 }] }));
    hit();
  });
  await new Promise((ok) => models.listen(0, "127.0.0.1", ok));
  after(() => models.close());
  const base = `http://127.0.0.1:${models.address().port}`;
  const b = await post("/api/providers/save", { id: "gemini-custom", baseUrl: base, modelsUrl: base + "/v1beta/models", defaultModel: "b1", apiKey: "fixture-only" });
  assert.equal(b.ok, true, JSON.stringify(b));
  const sid = crypto.randomUUID();
  setSessModel(sid, { provider: "gemini-custom", model: "b1", effort: "" });
  let out = "";
  const p = handleLocalCommand("model", "b2", (t) => { out = t; }, sid);
  await gotHit;
  setSessModel(sid, { provider: "gemini-custom", model: "b3", effort: "" });   // 用户在会话面板选了 b3
  release();
  await p;
  assert.match(out, /没改成/);
  assert.equal(sessModel(sid).model, "b3", "后来在面板选的型号要留着");
  await post("/api/providers/save", { id: "gemini-custom", clearKey: true });
});

test("账本数组里的 null/畸形元素在加载时被清掉，不会让记账崩溃", async () => {
  const { _billForTest: B } = await import("../gw/providers.mjs");
  const j = B.billShape({ p: { tok: [null, ["x"], [1, 2, 3, 4]], spends: [null, [1, 2], ["a", 2]] } });
  assert.deepEqual(j.p.tok, [[1, 2, 3, 4]]);
  assert.deepEqual(j.p.spends, [[1, 2]]);
});
