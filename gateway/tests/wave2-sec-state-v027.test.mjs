// v0.2.7 波次 2 回归测试（保留隔离 D 类资产 office/docx-worker.js 内存上限守卫）
import test from "node:test";
import assert from "node:assert/strict";
import fs from "node:fs";
import path from "node:path";
import vm from "node:vm";
import { fileURLToPath } from "node:url";

const web = process.env.CCAPP_TEST_WEB || fileURLToPath(new URL("../web/", import.meta.url));
const read = (rel) => fs.readFileSync(path.join(web, rel), "utf8");

test("docx-worker.js DOCX_HTML_MAX (48 MiB)：恰好 48 MiB 成功，48 MiB + 1 拒绝并返回 tooBig", async () => {
  const src = read("office/docx-worker.js");
  const posted = [];
  let nextHtml = "";
  const selfObj = {
    mammoth: {
      convertToHtml: async () => ({ value: nextHtml }),
    },
    postMessage: (msg) => posted.push(msg),
  };
  const ctx = {
    self: selfObj,
    importScripts: () => {},
    ArrayBuffer,
    Uint8Array,
    DataView,
    Number,
    Error,
    String,
  };
  vm.runInNewContext(src, ctx);

  const LIMIT = 48 * 1024 * 1024;
  nextHtml = "a".repeat(LIMIT);
  await ctx.self.onmessage({ data: { id: 1, op: "convert", buffer: new ArrayBuffer(16) } });
  assert.equal(posted.length, 1);
  assert.equal(posted[0].id, 1);
  assert.equal(posted[0].error, undefined);
  assert.equal(posted[0].value.html.length, LIMIT);

  nextHtml = "a".repeat(LIMIT + 1);
  await ctx.self.onmessage({ data: { id: 2, op: "convert", buffer: new ArrayBuffer(16) } });
  assert.equal(posted.length, 2);
  assert.equal(posted[1].id, 2);
  assert.equal(posted[1].value, undefined);
  assert.equal(posted[1].error?.code, "tooBig");
});
