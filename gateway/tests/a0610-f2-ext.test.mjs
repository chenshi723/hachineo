// 0.6.10 审计 f2 车道：扩展域后端修复（J.1 / J.3 / J.4 / J.6 / J.10）
import "../gw/config.mjs";
import { test, after } from "node:test";
import assert from "node:assert/strict";
import fs from "node:fs";
import http from "node:http";
import path from "node:path";
import { CFG } from "../gw/config.mjs";
import { NEXT } from "../gw/http.mjs";
import { routeExtensions, SKILLS_DIR } from "../gw/extensions.mjs";
import { commandRoutes } from "../gw/commands.mjs";
import { bindAgyEnginePorts } from "../gw/engine-agy-adapter.mjs";
bindAgyEnginePorts();

async function serve(...routes) {
  const srv = http.createServer(async (req, res) => {
    const u = new URL(req.url, "http://x");
    for (const r of routes) if ((await r(req, res, u, u.pathname)) !== NEXT) return;
    res.writeHead(404).end();
  });
  await new Promise((ok) => srv.listen(0, "127.0.0.1", ok));
  after(() => srv.close());
  const base = `http://127.0.0.1:${srv.address().port}`;
  return {
    get: async (p) => { const r = await fetch(base + p); return { status: r.status, body: await r.json() }; },
    post: async (p, body, raw = false) => {
      const r = await fetch(base + p, { method: "POST", body: raw ? body : JSON.stringify(body), headers: raw ? {} : { "content-type": "application/json" } });
      return { status: r.status, body: await r.json() };
    },
  };
}
const go = await serve(routeExtensions, commandRoutes(() => []));

test("J.10 没有 SKILL.md 的同名目录会列出来，能删掉", async () => {
  const d = path.join(SKILLS_DIR, "zz-orphan-skill");
  fs.mkdirSync(d, { recursive: true });
  const r = await go.get("/api/ext/skills");
  assert.equal(r.status, 200);
  const it = (r.body.items || []).find((x) => x.dir === "zz-orphan-skill");
  assert.ok(it, "孤儿目录没列出来");
  assert.equal(it.orphan, true);
  const del = await go.post("/api/ext/skills/delete", { dir: "zz-orphan-skill" });
  assert.equal(del.body.ok, true);
  assert.equal(fs.existsSync(d), false);
});

test("J.6 / P1-37 ACP 下 /api/commands 返回 sealed=false（且兼容 /user:name 展开）", async () => {
  const r = await go.get("/api/commands");
  assert.equal(r.status, 200);
  assert.equal(r.body.sealed, false);
  const { expandCustomCommand } = await import("../gw/commands.mjs");
  const dir = path.join(CFG.home, ".claude", "commands");
  fs.mkdirSync(dir, { recursive: true });
  fs.writeFileSync(path.join(dir, "hello.md"), "---\ndescription: hi\n---\nHello $ARGUMENTS\n");
  const e1 = expandCustomCommand("/hello world");
  const e2 = expandCustomCommand("/user:hello world");
  assert.equal(e1.expanded, true);
  assert.equal(e1.text, "Hello world");
  assert.equal(e2.expanded, true);
  assert.equal(e2.text, "Hello world");
});

test("197-1.4 用户 commands 目录里的 .md 软链不会被当成指令读出来", async () => {
  const dir = path.join(CFG.home, ".claude", "commands");
  fs.mkdirSync(dir, { recursive: true });
  const secret = path.join(CFG.home, "secret-note.md");
  fs.writeFileSync(secret, "SECRET-BODY");
  fs.symlinkSync(secret, path.join(dir, "leak.md"));
  fs.writeFileSync(path.join(dir, "ok.md"), "---\ndescription: fine\n---\nhello\n");
  const r = await go.get("/api/commands");
  assert.equal(r.status, 200);
  const user = r.body.scopes.find((s) => s.scope === "user");
  assert.ok(user.items.some((i) => i.name === "ok"));
  assert.ok(!user.items.some((i) => i.name === "leak"), "软链指令被列出来了");
  assert.doesNotMatch(JSON.stringify(r.body), /SECRET-BODY/);
});
