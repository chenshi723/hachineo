import { CFG } from "../gw/config.mjs";
import "./fixtures/uc-baseline.mjs";
import { test, after } from "node:test";
import assert from "node:assert/strict";
import fs from "node:fs";
import path from "node:path";
import crypto from "node:crypto";

const { runAcpTurn, closeAllAcpClients } = await import("../gw/acp.mjs");
const { ACP_POOL } = await import("../gw/acp-pool.mjs");
const { findExistingAcpSessionFile } = await import("../gw/acp-store.mjs");

const tmpRoot = fs.mkdtempSync(path.join(CFG.workspace, "acp-cold-model-guard-"));

after(() => {
  closeAllAcpClients();
  try { fs.rmSync(tmpRoot, { recursive: true, force: true }); } catch {}
});

function writeMockScript(name, body) {
  const p = path.join(tmpRoot, name);
  fs.writeFileSync(p, body, "utf8");
  return p;
}

test("冷启动无模型清单且 set_config_option(model) 持续报 failed to get model config：重试 1 次后直接中止，不发 session/prompt、不写历史、不入池", async () => {
  const sid = crypto.randomUUID();
  const logFile = path.join(tmpRoot, "case1.log");
  fs.writeFileSync(logFile, "");
  const script = writeMockScript("mock-cold-err.mjs", `
import fs from "node:fs";
import readline from "node:readline";
const rl = readline.createInterface({ input: process.stdin });
const send = (o) => process.stdout.write(JSON.stringify(o) + "\\n");
const logFile = ${JSON.stringify(logFile)};
rl.on("close", () => process.exit(0));
rl.on("line", (line) => {
  if (!line.trim()) return;
  const msg = JSON.parse(line);
  if (msg.method === "initialize") {
    return send({ jsonrpc: "2.0", id: msg.id, result: { protocolVersion: 1, agentCapabilities: { sessionCapabilities: { resume: {} } }, authMethods: [{ id: "oauth-personal" }] } });
  }
  if (msg.method === "authenticate") return send({ jsonrpc: "2.0", id: msg.id, result: {} });
  if (msg.method === "session/resume") {
    return send({ jsonrpc: "2.0", id: msg.id, result: { sessionId: msg.params.sessionId } });
  }
  if (msg.method === "session/set_config_option") {
    fs.appendFileSync(logFile, "SET:" + msg.params.configId + "=" + msg.params.value + "\\n");
    return send({ jsonrpc: "2.0", id: msg.id, error: { code: -32603, message: "failed to get model config: Post loadCodeAssist: net/http: TLS handshake timeout" } });
  }
  if (msg.method === "session/prompt") {
    fs.appendFileSync(logFile, "PROMPT\\n");
    return send({ jsonrpc: "2.0", id: msg.id, result: { stopReason: "end_turn" } });
  }
});
`);

  const events = [];
  const res = await runAcpTurn({
    bin: process.execPath,
    args: [script],
    cwd: tmpRoot,
    env: process.env,
    sessionId: sid,
    prompt: "所以到底应该怎么修？",
    model: "gemini-4-neon",
    effort: "xhigh",
    authType: "oauth-personal",
    modelRetryDelayMs: 20,
    keepAlive: true,
    emit: (e) => events.push(e),
  });

  assert.equal(res.ok, false);
  assert.match(res.error || "", /未能拉取可用模型列表/);
  assert.ok(events.some((e) => e.type === "error" && /未能拉取可用模型列表/.test(e.message || "")));
  const calls = fs.readFileSync(logFile, "utf8").trim().split("\n").filter(Boolean);
  assert.deepEqual(calls, ["SET:model=gemini-4-neon", "SET:model=gemini-4-neon"], "应重试 1 次 set_config_option(model)，且不得继续发 session/prompt");
  assert.equal(ACP_POOL.has(sid), false, "半初始化失败进程不得入池");
  assert.equal(findExistingAcpSessionFile(sid), null, "未发 session/prompt 时不应往 jsonl 写入坏气泡");
});

test("冷启动无模型清单且 set_config_option(model) 静默返回空 configOptions：不得误判成功、不发 session/prompt、不入池", async () => {
  const sid = crypto.randomUUID();
  const logFile = path.join(tmpRoot, "case2.log");
  fs.writeFileSync(logFile, "");
  const script = writeMockScript("mock-cold-empty-cfg.mjs", `
import fs from "node:fs";
import readline from "node:readline";
const rl = readline.createInterface({ input: process.stdin });
const send = (o) => process.stdout.write(JSON.stringify(o) + "\\n");
const logFile = ${JSON.stringify(logFile)};
rl.on("close", () => process.exit(0));
rl.on("line", (line) => {
  if (!line.trim()) return;
  const msg = JSON.parse(line);
  if (msg.method === "initialize") {
    return send({ jsonrpc: "2.0", id: msg.id, result: { protocolVersion: 1, agentCapabilities: { sessionCapabilities: { resume: {} } } } });
  }
  if (msg.method === "session/resume") {
    return send({ jsonrpc: "2.0", id: msg.id, result: { sessionId: msg.params.sessionId, configOptions: [] } });
  }
  if (msg.method === "session/set_config_option") {
    fs.appendFileSync(logFile, "SET:" + msg.params.configId + "=" + msg.params.value + "\\n");
    return send({ jsonrpc: "2.0", id: msg.id, result: { configOptions: [] } });
  }
  if (msg.method === "session/prompt") {
    fs.appendFileSync(logFile, "PROMPT\\n");
    return send({ jsonrpc: "2.0", id: msg.id, result: { stopReason: "end_turn" } });
  }
});
`);

  const res = await runAcpTurn({
    bin: process.execPath,
    args: [script],
    cwd: tmpRoot,
    env: process.env,
    sessionId: sid,
    prompt: "重试测试",
    model: "gemini-4-neon",
    effort: "xhigh",
    modelRetryDelayMs: 20,
    keepAlive: true,
    emit: () => {},
  });

  assert.equal(res.ok, false);
  assert.match(res.error || "", /空模型列表/);
  const calls = fs.readFileSync(logFile, "utf8").trim().split("\n").filter(Boolean);
  assert.deepEqual(calls, ["SET:model=gemini-4-neon", "SET:model=gemini-4-neon"]);
  assert.equal(ACP_POOL.has(sid), false);
});

test("冷启动首次切模型失败、重试 1 次后恢复：刷新 configOptions、正常完成并可复用", async () => {
  const sid = crypto.randomUUID();
  const logFile = path.join(tmpRoot, "case3.log");
  fs.writeFileSync(logFile, "");
  const script = writeMockScript("mock-cold-recover.mjs", `
import fs from "node:fs";
import readline from "node:readline";
const rl = readline.createInterface({ input: process.stdin });
const send = (o) => process.stdout.write(JSON.stringify(o) + "\\n");
const logFile = ${JSON.stringify(logFile)};
let modelTry = 0;
let turn = 0;
rl.on("close", () => process.exit(0));
rl.on("line", (line) => {
  if (!line.trim()) return;
  const msg = JSON.parse(line);
  if (msg.method === "initialize") {
    return send({ jsonrpc: "2.0", id: msg.id, result: { protocolVersion: 1, agentCapabilities: { sessionCapabilities: { resume: {} } } } });
  }
  if (msg.method === "session/resume") {
    return send({ jsonrpc: "2.0", id: msg.id, result: { sessionId: msg.params.sessionId } });
  }
  if (msg.method === "session/set_mode") return send({ jsonrpc: "2.0", id: msg.id, result: {} });
  if (msg.method === "session/set_config_option") {
    fs.appendFileSync(logFile, "SET:" + msg.params.configId + "=" + msg.params.value + "\\n");
    if (msg.params.configId === "model") {
      modelTry++;
      if (modelTry === 1) {
        return send({ jsonrpc: "2.0", id: msg.id, error: { code: -32603, message: "failed to get model config: TLS handshake timeout" } });
      }
      return send({
        jsonrpc: "2.0",
        id: msg.id,
        result: {
          configOptions: [
            { id: "model", currentValue: "gemini-4-neon", options: [{ value: "gemini-4-neon" }] },
            { id: "thought_level", currentValue: "high", options: [{ value: "high" }, { value: "xhigh" }] },
          ],
        },
      });
    }
    return send({
      jsonrpc: "2.0",
      id: msg.id,
      result: {
        configOptions: [
          { id: "model", currentValue: "gemini-4-neon", options: [{ value: "gemini-4-neon" }] },
          { id: "thought_level", currentValue: "xhigh", options: [{ value: "high" }, { value: "xhigh" }] },
        ],
      },
    });
  }
  if (msg.method === "session/prompt") {
    turn++;
    send({ jsonrpc: "2.0", method: "session/update", params: { sessionId: msg.params.sessionId, update: { sessionUpdate: "agent_message_chunk", content: { type: "text", text: "ok-" + turn } } } });
    return send({ jsonrpc: "2.0", id: msg.id, result: { stopReason: "end_turn" } });
  }
});
`);

  const r1 = await runAcpTurn({
    bin: process.execPath,
    args: [script],
    cwd: tmpRoot,
    env: process.env,
    sessionId: sid,
    prompt: "第一轮",
    model: "gemini-4-neon",
    effort: "xhigh",
    modelRetryDelayMs: 20,
    keepAlive: true,
    emit: () => {},
  });
  assert.equal(r1.ok, true, r1.error);
  assert.equal(r1.resultText, "ok-1");
  assert.equal(ACP_POOL.has(sid), true);
  assert.equal(ACP_POOL.get(sid)?.model, "gemini-4-neon");
  assert.equal(ACP_POOL.get(sid)?.effort, "xhigh");
  assert.ok(Array.isArray(ACP_POOL.get(sid)?.configOptions) && ACP_POOL.get(sid).configOptions.length === 2, "重试成功后应刷新池里的 configOptions");

  // 第二轮复用：模型和思考强度均已生效，不应重复下发 set_config_option
  const r2 = await runAcpTurn({
    bin: process.execPath,
    args: [script],
    cwd: tmpRoot,
    env: process.env,
    sessionId: sid,
    prompt: "第二轮",
    model: "gemini-4-neon",
    effort: "xhigh",
    modelRetryDelayMs: 20,
    keepAlive: true,
    emit: () => {},
  });
  assert.equal(r2.ok, true, r2.error);
  assert.equal(r2.reused, true);
  assert.equal(r2.resultText, "ok-2");
  const calls = fs.readFileSync(logFile, "utf8").trim().split("\n").filter(Boolean);
  assert.deepEqual(calls, [
    "SET:model=gemini-4-neon",
    "SET:model=gemini-4-neon",
    "SET:thought_level=xhigh",
  ]);
});

test("兜底：session/prompt 若仍吐出 failed to construct executor unknown model key，则该进程不入池", async () => {
  const sid = crypto.randomUUID();
  const script = writeMockScript("mock-exec-model-not-found.mjs", `
import readline from "node:readline";
const rl = readline.createInterface({ input: process.stdin });
const send = (o) => process.stdout.write(JSON.stringify(o) + "\\n");
rl.on("close", () => process.exit(0));
rl.on("line", (line) => {
  if (!line.trim()) return;
  const msg = JSON.parse(line);
  if (msg.method === "initialize") {
    return send({ jsonrpc: "2.0", id: msg.id, result: { protocolVersion: 1, agentCapabilities: { sessionCapabilities: { resume: {} } } } });
  }
  if (msg.method === "session/resume") {
    return send({ jsonrpc: "2.0", id: msg.id, result: { sessionId: msg.params.sessionId } });
  }
  if (msg.method === "session/set_mode") return send({ jsonrpc: "2.0", id: msg.id, result: {} });
  if (msg.method === "session/prompt") {
    send({
      jsonrpc: "2.0",
      method: "session/update",
      params: {
        sessionId: msg.params.sessionId,
        update: {
          sessionUpdate: "agent_message_chunk",
          content: { type: "text", text: "\\n⚠ failed to construct executor: unknown model key MODEL_PLACEHOLDER_M36: model not found\\n" },
        },
      },
    });
    return send({ jsonrpc: "2.0", id: msg.id, result: { stopReason: "end_turn" } });
  }
});
`);

  const r1 = await runAcpTurn({
    bin: process.execPath,
    args: [script],
    cwd: tmpRoot,
    env: process.env,
    sessionId: sid,
    prompt: "兜底测试",
    model: "gpt-6.2-astra",
    agentModel: "",
    keepAlive: true,
    emit: () => {},
  });
  assert.equal(r1.ok, true);
  assert.equal(ACP_POOL.has(sid), false, "命中 unknown model key 执行器构造失败的进程不得留在常驻池中");
});
