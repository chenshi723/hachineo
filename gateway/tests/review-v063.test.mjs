// v0.6.3 续查（#133–#136）里网关能测的几项
import "../gw/config.mjs";
import { test } from "node:test";
import assert from "node:assert/strict";

// 假请求：路由函数只用到 method、数据流和 writeHead/end
import { Readable } from "node:stream";
async function call(route, method, p, body) {
  const req = Readable.from(body == null ? [] : [Buffer.from(JSON.stringify(body))]); req.method = method; req.headers = {};
  let code = 0, out = "";
  const res = { req: null, writeHead: (c) => { code = c; }, end: (b) => { out = String(b || ""); } };
  await route(req, res, new URL("http://x" + p), p);
  return { code, json: out ? JSON.parse(out) : null };
}

test("常用指令：正文刚好 64 KB 也能存下、列表里看得见（#133）", async () => {
  const { commandRoutes, listCmds } = await import("../gw/commands.mjs");
  const route = commandRoutes(() => []);
  const body = "x".repeat(64 * 1024);
  const r = await call(route, "POST", "/api/commands/save", { scope: "user", name: "big64", body, description: "说明" });
  assert.equal(r.json.ok, true);
  assert.ok(listCmds("user").items.some((c) => c.name === "big64"), "刚存的要列得出来");
  const r2 = await call(route, "POST", "/api/commands/save", { scope: "user", name: "big65", body: body + "x" });
  assert.equal(r2.json.ok, false);
});

test("skills frontmatter：说明里带双引号/单引号的合法转义正确解开", async () => {
  const fs = (await import("node:fs")).default, path = (await import("node:path")).default, { CFG } = await import("../gw/config.mjs");
  const { skillMeta } = await import("../gw/extensions.mjs");
  const dir = fs.mkdtempSync(path.join(CFG.home, "fm-"));
  fs.writeFileSync(path.join(dir, "SKILL.md"), "---\nname: q\ndescription: \"说 \\\"你好\\\"\"\n---\n");
  assert.match(skillMeta(dir).description, /说 "你好"/);
  fs.writeFileSync(path.join(dir, "SKILL.md"), "---\nname: s\ndescription: 'it''s ok'\n---\n");
  assert.equal(skillMeta(dir).description, "it's ok");
  fs.rmSync(dir, { recursive: true, force: true });
});
