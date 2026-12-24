// 跨片跟进复现（C2/C6/C7/C16）：根因在 run.mjs / acp.mjs（B 片），本片不改。
// 以下 4 个测试在修复前已确认跑红（2026-11-20，fix-c- 全量 21 个测试 0 通过时），
// 现改为 test.skip 留给跟进方：修完对应文件后取消跳过即可变绿。密钥、模型名全是 fixture。
import "../gw/config.mjs";   // 放最前：没走 scripts/test.mjs（没有临时 home）就在这里拦下，下面一行都不跑
import { test } from "node:test";
import assert from "node:assert/strict";
import fs from "node:fs";
import path from "node:path";
import { CFG, PATHS } from "../gw/config.mjs";
import { createMockAcp } from "./fixtures/mock-acp.mjs";

function mockAgy(tmp, body) {
  const mockBin = path.join(tmp, "mock-agy");
  fs.writeFileSync(mockBin, `#!${process.execPath}\n${body}\n`, { mode: 0o755 });
  return mockBin;
}
const BASE_MOCK = `
const readline = require("node:readline");
const rl = readline.createInterface({ input: process.stdin, crlfDelay: Infinity });
const send = (o) => process.stdout.write(JSON.stringify(o) + "\\n");
rl.on("line", (line) => {
  const t = line.trim(); if (!t) return;
  const msg = JSON.parse(t);
  if (msg.method === "initialize") return send({ jsonrpc: "2.0", id: msg.id, result: { protocolVersion: 1, agentCapabilities: { loadSession: true }, authMethods: [] } });
  if (msg.method === "session/new") return send({ jsonrpc: "2.0", id: msg.id, result: { sessionId: "sess-cross-1", models: { currentModelId: "gemini-3.8-flash", availableModels: [{ modelId: "gemini-3.8-flash" }] }, configOptions: [{ id: "model", options: [{ value: "gemini-3.8-flash" }] }] } });
  if (msg.method === "session/set_config_option" || msg.method === "session/set_mode") return send({ jsonrpc: "2.0", id: msg.id, result: { ok: true } });
  if (msg.method === "session/prompt") {
    send({ jsonrpc: "2.0", method: "session/update", params: { sessionId: "sess-cross-1", update: { sessionUpdate: "agent_message_chunk", content: { type: "text", text: "ok" } } } });
    return send({ jsonrpc: "2.0", id: msg.id, result: { stopReason: "end_turn" } });
  }
});
`;

// C2：run.mjs 的 authType 默认映射把非登录厂商都标成 gemini-api-key。
// 测真实接线：providers.mjs 导出的 acpAuthType（run.mjs 即用它），不再内联旧表达式复述。
test("C2（跨片：run.mjs）：非 Gemini 厂商不得默认映射成 gemini-api-key", async () => {
  const { acpAuthType, providerById, PROVIDERS_CFG } = await import("../gw/providers.mjs");
  const { startRun } = await import("../gw/run.mjs");
  const { closeAllAcpClients } = await import("../gw/acp.mjs");
  const { SETTINGS } = await import("../gw/settings-store.mjs");
  const { onPublish } = await import("../gw/bus.mjs");
  const { ucKeep, ucPending } = await import("../gw/userconf.mjs");
  (await import("../gw/engine-agy-adapter.mjs")).bindAgyEnginePorts();

  assert.equal(acpAuthType({ id: "third-bearer", login: false, authStyle: "bearer" }), "third-bearer-api-key", "第三方厂商用自己的 api-key 类型");
  assert.equal(acpAuthType(providerById("gemini-key")), "gemini-api-key", "真 Gemini 厂商仍是 gemini-api-key");
  assert.equal(acpAuthType(providerById("gemini-custom")), "gemini-api-key", "自定义 Gemini 厂商是 gemini-api-key");
  assert.equal(acpAuthType(providerById("antigravity")), "oauth-personal", "登录类厂商是 oauth-personal");
  assert.equal(acpAuthType(providerById("antigravity-enterprise")), "oauth-business", "企业登录保持 oauth-business");
  assert.equal(acpAuthType({ id: "anthropic-key", login: false, authStyle: "x-api-key" }), "anthropic-key-api-key");
  assert.notEqual(acpAuthType({ id: "third-bearer", login: false, authStyle: "bearer" }), "gemini-api-key", "非 Gemini 厂商不得默认成 Gemini 认证方式");

  // 真实运行 startRun + mock-acp 验证 authenticate methodId 行为接线
  const prevAgy = PATHS.agy;
  const prevTitle = SETTINGS.titleModel;
  const origFetch = globalThis.fetch;
  const prevGeminiKey = PROVIDERS_CFG.providers["gemini-key"];
  const cwd = fs.mkdtempSync(path.join(CFG.workspace, "fix-c-c2-"));
  const mock = createMockAcp({
    sessionId: "sess-c2-auth",
    authMethods: [{ id: "gemini-api-key" }, { id: "third-vendor-api-key" }, { id: "third-custom-auth" }],
  });
  const events = [];
  const off = onPublish((e) => events.push(e));
  globalThis.fetch = async () => { throw new Error("blocked in test"); };
  SETTINGS.titleModel = "off";
  PATHS.agy = mock.execBin;
  try {
    // 1) Gemini API-key 厂商：startRun 发出 authenticate(methodId = "gemini-api-key")
    PROVIDERS_CFG.providers["gemini-key"] = { ...prevGeminiKey, apiKey: "sk-gemini-fixture", baseUrl: "http://127.0.0.1:1" };
    ucKeep(ucPending()?.rels || []);
    mock.resetTrace();
    await startRun({ id: "c2-run-gemini", message: "hi", cwd, provider: "gemini-key" });
    closeAllAcpClients();
    const gemAuth = mock.authCalls();
    assert.equal(gemAuth.length, 1, "Gemini 厂商应调用一次 authenticate");
    assert.equal(gemAuth[0]?.methodId, "gemini-api-key");
    assert.equal(gemAuth[0]?._meta?.["api-key"], "sk-gemini-fixture");

    // 2) 未声明 authType / protocol:"gemini" 的非 Gemini API-key 厂商：acpAuthType 得出 "<id>-api-key"，
    //    run.mjs 不得回落发 "gemini-api-key"（acp.mjs 按非官方 vendor api-key 跳过 authenticate 且回合成功）
    PROVIDERS_CFG.providers["third-vendor"] = {
      id: "third-vendor", label: "Third Vendor", login: false, authStyle: "gemini-api-key",
      apiKey: "sk-third-fixture", baseUrl: "http://127.0.0.1:1", defaultModel: "gemini-3.8-flash",
    };
    assert.equal(acpAuthType(providerById("third-vendor")), "third-vendor-api-key");
    ucKeep(ucPending()?.rels || []);
    mock.resetTrace();
    await startRun({ id: "c2-run-third", message: "hi", cwd, provider: "third-vendor" });
    closeAllAcpClients();
    const thirdEnd = events.find((e) => e.runId === "c2-run-third" && e.type === "run_end");
    assert.equal(thirdEnd?.failed, false, "非 Gemini 厂商回合应正常完成");
    const thirdAuth = mock.authCalls();
    assert.equal(thirdAuth.some((a) => a?.methodId === "gemini-api-key"), false,
      "非 Gemini 厂商不得被默认映射并发送 gemini-api-key：" + JSON.stringify(thirdAuth));
    assert.equal(thirdAuth.length, 0, "third-vendor-api-key 走 vendor 路径跳过官方 authenticate：" + JSON.stringify(thirdAuth));

    // 3) 显式声明非 Gemini authType 的 API-key 厂商：authenticate 透传其自身 methodId
    PROVIDERS_CFG.providers["third-custom"] = {
      id: "third-custom", label: "Third Custom", login: false, authType: "third-custom-auth", authStyle: "gemini-api-key",
      apiKey: "sk-custom-fixture", baseUrl: "http://127.0.0.1:1", defaultModel: "gemini-3.8-flash",
    };
    ucKeep(ucPending()?.rels || []);
    mock.resetTrace();
    await startRun({ id: "c2-run-custom", message: "hi", cwd, provider: "third-custom" });
    closeAllAcpClients();
    const customAuth = mock.authCalls();
    assert.equal(customAuth.length, 1);
    assert.equal(customAuth[0]?.methodId, "third-custom-auth");
  } finally {
    off();
    closeAllAcpClients();
    PROVIDERS_CFG.providers["gemini-key"] = prevGeminiKey;
    delete PROVIDERS_CFG.providers["third-vendor"];
    delete PROVIDERS_CFG.providers["third-custom"];
    PATHS.agy = prevAgy;
    SETTINGS.titleModel = prevTitle;
    globalThis.fetch = origFetch;
    ucKeep(ucPending()?.rels || []);
    mock.cleanup();
    fs.rmSync(cwd, { recursive: true, force: true });
  }
});

// C6：ACP 模型切换静默失败——agy 没有该模型时 init 不得宣称已切
test("C6（跨片：acp.mjs）：agy 没有 gemini-4-neon 时，init 不得宣称已用它", async () => {
  const { runAcpTurn, closeAcpSession } = await import("../gw/acp.mjs");
  const tmp = fs.mkdtempSync(path.join(CFG.home, "fix-c-c6-"));
  const mockBin = mockAgy(tmp, BASE_MOCK);
  const events = [];
  const res = await runAcpTurn({ bin: process.execPath, args: [mockBin], cwd: CFG.workspace, env: process.env,
    prompt: "hello", model: "gemini-4-neon", effort: "high", keepAlive: false, emit: (e) => events.push(e) });
  closeAcpSession("sess-cross-1");
  const initEv = events.find((e) => e.type === "init");
  assert.ok(res.ok === false || initEv?.model !== "gemini-4-neon",
    "agy 没接受该模型时，要么报错、要么 init 报真实模型，不能宣称已切：" + JSON.stringify({ ok: res.ok, initModel: initEv?.model }));
});

// C7：/compact 假成功——post > pre 时不得补发 compacted
test("C7（跨片：acp.mjs）：/compact 后上下文不降反升时不得发 compacted", async () => {
  const { runAcpTurn, closeAcpSession } = await import("../gw/acp.mjs");
  const tmp = fs.mkdtempSync(path.join(CFG.home, "fix-c-c7-"));
  const mockBin = mockAgy(tmp, `
const readline = require("node:readline");
const rl = readline.createInterface({ input: process.stdin, crlfDelay: Infinity });
const send = (o) => process.stdout.write(JSON.stringify(o) + "\\n");
let n = 0;
rl.on("line", (line) => {
  const t = line.trim(); if (!t) return;
  const msg = JSON.parse(t);
  if (msg.method === "initialize") return send({ jsonrpc: "2.0", id: msg.id, result: { protocolVersion: 1, agentCapabilities: { loadSession: true } } });
  if (msg.method === "session/new") return send({ jsonrpc: "2.0", id: msg.id, result: { sessionId: "sess-cross-1" } });
  if (msg.method === "session/set_mode" || msg.method === "session/set_config_option") return send({ jsonrpc: "2.0", id: msg.id, result: { ok: true } });
  if (msg.method === "session/prompt") {
    n++;
    if (n === 1) {
      send({ jsonrpc: "2.0", method: "session/update", params: { sessionId: "sess-cross-1", update: { sessionUpdate: "usage_update", used: 180000, size: 1048576 } } });
      return send({ jsonrpc: "2.0", id: msg.id, result: { stopReason: "end_turn" } });
    }
    send({ jsonrpc: "2.0", method: "session/update", params: { sessionId: "sess-cross-1", update: { sessionUpdate: "agent_message_chunk", content: { type: "text", text: "compacting is not supported" } } } });
    send({ jsonrpc: "2.0", method: "session/update", params: { sessionId: "sess-cross-1", update: { sessionUpdate: "usage_update", used: 190000, size: 1048576 } } });
    return send({ jsonrpc: "2.0", id: msg.id, result: { stopReason: "end_turn", usage: { inputTokens: 190000, outputTokens: 400 } } });
  }
});
`);
  await runAcpTurn({ bin: process.execPath, args: [mockBin], cwd: CFG.workspace, env: process.env,
    prompt: "hello", keepAlive: true, emit: () => {} });
  const evs = [];
  await runAcpTurn({ bin: process.execPath, args: [mockBin], cwd: CFG.workspace, env: process.env,
    prompt: "/compact", sessionId: "sess-cross-1", keepAlive: true, emit: (e) => evs.push(e) });
  closeAcpSession("sess-cross-1");
  const compacted = evs.find((e) => e.type === "compacted");
  assert.equal(compacted, undefined, "post(190000) > pre(180000) 时不得补发 compacted：" + JSON.stringify(compacted));
});

// C16：无 usage_update 时整轮累计用量不得冒充单步上下文
test("C16（跨片：acp.mjs）：全程无 usage_update 时，累计 900000 不得当成 context_tokens", async () => {
  const { runAcpTurn, closeAcpSession } = await import("../gw/acp.mjs");
  const tmp = fs.mkdtempSync(path.join(CFG.home, "fix-c-c16-"));
  const mockBin = mockAgy(tmp, `
const readline = require("node:readline");
const rl = readline.createInterface({ input: process.stdin, crlfDelay: Infinity });
const send = (o) => process.stdout.write(JSON.stringify(o) + "\\n");
rl.on("line", (line) => {
  const t = line.trim(); if (!t) return;
  const msg = JSON.parse(t);
  if (msg.method === "initialize") return send({ jsonrpc: "2.0", id: msg.id, result: { protocolVersion: 1, agentCapabilities: { loadSession: true } } });
  if (msg.method === "session/new") return send({ jsonrpc: "2.0", id: msg.id, result: { sessionId: "sess-cross-1" } });
  if (msg.method === "session/set_mode" || msg.method === "session/set_config_option") return send({ jsonrpc: "2.0", id: msg.id, result: { ok: true } });
  if (msg.method === "session/prompt") {
    send({ jsonrpc: "2.0", method: "session/update", params: { sessionId: "sess-cross-1", update: { sessionUpdate: "agent_message_chunk", content: { type: "text", text: "done" } } } });
    return send({ jsonrpc: "2.0", id: msg.id, result: { stopReason: "end_turn", usage: { inputTokens: 900000, outputTokens: 5000, totalTokens: 905000 } } });
  }
});
`);
  const res = await runAcpTurn({ bin: process.execPath, args: [mockBin], cwd: CFG.workspace, env: process.env,
    prompt: "hello", keepAlive: false, emit: () => {} });
  closeAcpSession("sess-cross-1");
  assert.notEqual(res.usage?.context_tokens, 900000, "整轮累计值不得冒充单步上下文，实际 context_tokens=" + res.usage?.context_tokens);
});
