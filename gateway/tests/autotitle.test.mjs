// 自动起名（gw/autotitle.mjs，讨论 #60）：第一轮回答怎么取、提示词里带上回答
import "../gw/config.mjs";
import { test } from "node:test";
import assert from "node:assert/strict";
import fs from "node:fs";
import path from "node:path";
import { CFG, reqLang } from "../gw/config.mjs";
import { _firstReply, _openingState, _resolveAutoTitleModelForTest, parseTitles, systemPrompt, userPrompt, validateTitle } from "../gw/autotitle.mjs";
import { PROVIDER } from "../gw/providers.mjs";

const L = (o) => JSON.stringify(o);
const user = (c) => L({ type: "user", message: { role: "user", content: c } });
const asst = (c) => L({ type: "assistant", message: { role: "assistant", content: c } });

test("第一轮回答：只要文字，跳过工具结果与子代理，到第二个提问为止", async () => {
  const f = path.join(CFG.home, "autotitle-fixture.jsonl");
  fs.writeFileSync(f, [
    L({ type: "summary", summary: "x" }),
    user("<command-name>/model</command-name>"),
    user("帮我看看为什么构建失败"),
    asst([{ type: "thinking", thinking: "想" }, { type: "text", text: "先看日志。" }]),
    asst([{ type: "tool_use", id: "t1", name: "Bash", input: {} }]),
    user([{ type: "tool_result", tool_use_id: "t1", content: "error: x" }]),
    L({ type: "assistant", isSidechain: true, message: { content: [{ type: "text", text: "子代理的话" }] } }),
    asst([{ type: "text", text: "是缺了依赖。" }]),
    user("那怎么装"),
    asst([{ type: "text", text: "第二轮的回答" }]),
  ].join("\n") + "\n");
  const r = await _firstReply(f);
  assert.equal(r, "先看日志。\n是缺了依赖。");
  fs.writeFileSync(f, [user("长问题"), asst([{ type: "text", text: "甲".repeat(3000) + "尾巴" }])].join("\n") + "\n");
  const r2 = await _firstReply(f);
  assert.ok(r2.length < 1300 && r2.endsWith("尾巴") && r2.includes("…"));
  fs.rmSync(f);
});

test("提示词带上回答节选；补档的不带", () => {
  const p = userPrompt("", [{ n: 1, open: true, src: "- 问题", reply: "回答内容", prev: null }], null);
  assert.ok(p.includes("回答内容"));
  assert.ok(!userPrompt("", [{ n: 1, open: true, src: "- 问题", prev: null }], null).includes("excerpt"));
});

test("超长的行（大段工具输出）不拼出来，跳过后照常往下读", async () => {
  const f = path.join(CFG.home, "autotitle-big.jsonl");
  const big = user([{ type: "tool_result", tool_use_id: "t", content: "x".repeat(3 << 20) }]);
  fs.writeFileSync(f, [user("问"), asst([{ type: "text", text: "前" }]), big, asst([{ type: "text", text: "后" }])].join("\n") + "\n");
  assert.equal(await _firstReply(f), "前\n后");
  fs.rmSync(f);
});

test("跨块的长行（几百 KB，没到跳过线）照常拼起来", async () => {
  const f = path.join(CFG.home, "autotitle-cross.jsonl");
  fs.writeFileSync(f, [user("问"), asst([{ type: "text", text: "头" + "y".repeat(300 << 10) + "尾" }])].join("\n") + "\n");
  const r = await _firstReply(f);
  assert.ok(r.startsWith("头") && r.endsWith("尾"));
  fs.rmSync(f);
});

test("解析模型回话与起名提示词语言", () => {
  assert.deepEqual(parseTitles('好的：\n```json\n{"1":"补齐接口","2":"修复 401","x":"不要"}\n```'), { 1: "补齐接口", 2: "修复 401" });
  assert.deepEqual(parseTitles("没有 JSON"), {});
  assert.deepEqual(parseTitles('{"3": 5}'), {});
  reqLang({ headers: { "x-cc-lang": "es" } });
  assert.match(systemPrompt(), /write in Spanish/);
  reqLang({ headers: { "x-cc-lang": "zh" } });
  assert.match(systemPrompt(), /用中文/);
});

test("validateTitle 与 openingState：校验题名规则并只识别未压缩的前两轮会话", async () => {
  assert.deepEqual(validateTitle("「修复登录失效问题」", "zh"), { ok: true, title: "修复登录失效问题", errors: [] });
  assert.equal(validateTitle("你好，帮我修 bug！", "zh").ok, false);
  assert.equal(validateTitle("Fix login token refresh", "en").ok, true);
  assert.equal(validateTitle("Fix bug on 2026-10-22", "en").ok, false);

  const f = path.join(CFG.home, "autotitle-open.jsonl");
  fs.writeFileSync(f, [user("第一问"), asst([{ type: "text", text: "答一" }]), user("第二问")].join("\n") + "\n");
  assert.deepEqual(await _openingState(f), { turns: 2, compacted: false });

  fs.writeFileSync(f, [user("第一问"), user("第二问"), user("第三问")].join("\n") + "\n");
  assert.equal((await _openingState(f)).turns > 2, true);

  fs.writeFileSync(f, [user("第一问"), L({ type: "system", subtype: "compact_boundary" })].join("\n") + "\n");
  assert.equal((await _openingState(f)).compacted, true);
  fs.rmSync(f);
});

test("codex-relay 自动起名型号校验：识别 defaultModel / extraModels 并拒绝异家 titleModel", () => {
  const relayP = {
    id: PROVIDER.id,
    protocol: "codex-relay",
    defaultModel: "deepseek-chat",
    extraModels: [{ id: "deepseek-reasoner" }, "glm-5"],
  };
  assert.equal(_resolveAutoTitleModelForTest(relayP, "deepseek-reasoner", ""), "deepseek-reasoner");
  assert.equal(_resolveAutoTitleModelForTest(relayP, "glm-5", "glm-5"), "glm-5");
  assert.equal(_resolveAutoTitleModelForTest(relayP, "deepseek-reasoner", "claude-sonnet-4"), "deepseek-reasoner");
  assert.equal(_resolveAutoTitleModelForTest(relayP, "unknown-foreign-model", "claude-sonnet-4"), "deepseek-chat");
  // 不同 provider 的全局 titleModel 不得串到当前 relayP
  const otherRelay = { ...relayP, id: "other-codex-relay" };
  assert.equal(_resolveAutoTitleModelForTest(otherRelay, "deepseek-reasoner", "glm-5"), "deepseek-reasoner");
});
