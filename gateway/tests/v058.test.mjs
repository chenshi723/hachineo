// v0.5.7 独立审查的网关一侧：组件技能名、响应体上限
import "../gw/config.mjs";   // 放最前：没走 scripts/test.mjs 就在这里拦下
import { test, after } from "node:test";
import assert from "node:assert/strict";
import fs from "node:fs";
import path from "node:path";
import http from "node:http";
import { CFG } from "../gw/config.mjs";

test("组件技能名：只认一层的正常名字，.. 、带斜杠、绝对路径都不给（M1）", async () => {
  const { skillDst } = await import("../gw/components.mjs");
  const { SKILLS_DIR } = await import("../gw/extensions.mjs");
  assert.equal(skillDst("blender"), path.join(SKILLS_DIR, "blender"));
  assert.equal(skillDst("my_skill-1.2"), path.join(SKILLS_DIR, "my_skill-1.2"));
  for (const bad of ["..", ".", "../x", "a/b", "/etc", "", "a".repeat(65), null, 3]) assert.equal(skillDst(bad), null, String(bad));
});

test("读响应体有上限：声明超长、实际超长都断开；正常的照读（L5）", async () => {
  const { fetchText } = await import("../gw/http.mjs");
  const srv = http.createServer((req, res) => {
    if (req.url === "/ok") return res.end('{"data":[]}');
    if (req.url === "/big-declared") { res.writeHead(200, { "content-length": String(64 << 20) }); return res.end(); }
    res.writeHead(200);                    // 不报长度，一块块推
    const chunk = Buffer.alloc(1 << 20, 97); let n = 0;
    const push = () => { while (n < 20 && res.write(chunk)) n++; if (n < 20) res.once("drain", () => { n++; push(); }); else res.end(); };
    push();
  });
  await new Promise((ok) => srv.listen(0, "127.0.0.1", ok));
  after(() => srv.close());
  const u = (p) => `http://127.0.0.1:${srv.address().port}${p}`;
  assert.equal(await fetchText(await fetch(u("/ok"))), '{"data":[]}');
  await assert.rejects(fetchText(await fetch(u("/big-declared"))), /too large/);
  await assert.rejects(fetchText(await fetch(u("/stream")), 4 << 20), /too large/);
});
