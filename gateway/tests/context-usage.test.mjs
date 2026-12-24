import "../gw/config.mjs";   // 放最前：没走 scripts/test.mjs（没有临时 home）就在这里拦下，下面一行都不跑
import test from "node:test";
import assert from "node:assert/strict";
import fs from "node:fs";
import os from "node:os";
import path from "node:path";
import { promptTokens, readSessionPage } from "../gw/transcript.mjs";

const zero = { input_tokens: 0, cache_read_input_tokens: 0, cache_creation_input_tokens: 0, output_tokens: 0 };
const usage = { input_tokens: 145, cache_read_input_tokens: 101376, cache_creation_input_tokens: 0, output_tokens: 5831 };
const assistant = (u, extra = {}) => ({ type: "assistant", message: { id: "m", model: "test-model", usage: u, content: [{ type: "text", text: "ok" }] }, ...extra });

test("缓存命中的输入也是上下文的一部分", () => {
  assert.equal(promptTokens({ input_tokens: 0, cache_read_input_tokens: 100000, cache_creation_input_tokens: 1200 }), 101200);
});

async function page(events, opts = {}) {
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), "context-usage-"));
  const file = path.join(dir, "session.jsonl");
  try {
    fs.writeFileSync(file, events.map((e) => JSON.stringify(e) + "\n").join(""));
    return await readSessionPage(file, opts);
  } finally { fs.rmSync(dir, { recursive: true, force: true }); }
}
const user = (text = "question") => ({ type: "user", message: { content: text } });

test("历史跳过合成、错误及占位零用量消息", async () => {
  const synthetic = assistant(zero);
  synthetic.message.model = "<synthetic>";
  const r = await page([user(), assistant(usage), synthetic, assistant(zero), assistant({ input_tokens: 999 }, { isApiErrorMessage: true })]);
  assert.equal(r.contextTokens, 101521);
});

test("正在实时回放的消息不重复渲染，但用量元数据不能排除", async () => {
  const r = await page([
    { ...user("old"), timestamp: "2026-10-26T12:00:00.000Z" },
    { ...assistant({ input_tokens: 500 }), timestamp: "2026-10-26T12:00:01.000Z" },
    { ...user("live"), timestamp: "2026-10-26T13:00:00.000Z" },
    { ...assistant(usage), timestamp: "2026-10-26T13:00:01.000Z" },
  ], { excludeFrom: Date.parse("2026-10-26T13:00:00.000Z") });
  assert.equal(r.contextTokens, 101521);
  assert.deepEqual(r.items.map((e) => e.text), ["old", "ok"]);
});

test("历史的子代理和元消息不覆盖主会话用量", async () => {
  const r = await page([user(), assistant(usage), assistant({ input_tokens: 100 }, { isSidechain: true }), assistant({ input_tokens: 200 }, { isMeta: true })]);
  assert.equal(r.contextTokens, 101521);
});

test("历史只有占位消息时用量未知，而不是真实的零", async () => {
  assert.equal((await page([user(), assistant(zero)])).contextTokens, null);
});

test("历史压缩边界使用压缩后的用量", async () => {
  const r = await page([user(), assistant(usage), { type: "system", subtype: "compact_boundary", compactMetadata: { postTokens: 12345 } }, assistant(zero)]);
  assert.equal(r.contextTokens, 12345);
});

test("压缩后的用量缺失时不能回退到压缩前的旧值", async () => {
  const r = await page([user(), assistant(usage), { type: "system", subtype: "compact_boundary", compact_metadata: {} }, assistant(zero)]);
  assert.equal(r.contextTokens, null);
});
