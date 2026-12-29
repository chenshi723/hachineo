import { describe, it, after } from "node:test";
import assert from "node:assert/strict";
import fs from "node:fs";
import http from "node:http";
import net from "node:net";
import os from "node:os";
import path from "node:path";
import { EventEmitter } from "node:events";
import { Readable } from "node:stream";

// 独立隔离环境 + APP_ENGINE=codex（模拟真机 workspace 在 home/workspace 下的布局）
const tmpRoot = fs.realpathSync(fs.mkdtempSync(path.join(os.tmpdir(), "codex-e2e-")));
const testHome = path.join(tmpRoot, "home");
const testCodexHome = path.join(testHome, ".codex");
const testWorkspace = path.join(testHome, "workspace");
const testTmp = path.join(tmpRoot, "tmp");
fs.mkdirSync(testCodexHome, { recursive: true });
fs.mkdirSync(testWorkspace, { recursive: true });
fs.mkdirSync(testTmp, { recursive: true });

process.env.CCAPP_TEST = "1";
process.env.APP_ENGINE = "codex";
process.env.HOME = testHome;
process.env.CCAPP_HOME = testHome;
process.env.CODEX_HOME = testCodexHome;
process.env.CCAPP_WORKSPACE = testWorkspace;
process.env.CCAPP_TMP = testTmp;
delete process.env.CCAPP_PREFIX;
delete process.env.CCAPP_DATA_DIR;
delete process.env.CCAPP_RUNTIME;

const { bindEnginePorts } = await import("../gw/engine-port.mjs");
const { CODEX_ENGINE_PORTS, routeCodex } = await import("../gw/engine-codex-adapter.mjs");
const { SETTINGS } = await import("../gw/settings.mjs");
const { applyProvider, fetchProviderModels, routeProviders } = await import("../gw/providers.mjs");
const { buildCapabilities, routeCaps } = await import("../gw/caps.mjs");
const { buildHardenedGitEnv } = await import("../gw/codex-guard.mjs");
const { createCodexPool, defaultCodexShardsBase } = await import("../gw/codex-pool.mjs");
const { buildCodexTurnInput, runCodexTurn } = await import("../gw/codex-turn.mjs");
const { closeCodexIngress, codexIngressFor } = await import("../gw/codex-proxy.mjs");
const { allowCodexTunnelEndpoint, clearCodexTunnelEndpoints, createCodexNetTunnel } = await import("../gw/codex-tunnel.mjs");
const { addMcp, disableMcp, editMcp, enableMcp, getMcp, listMcp, removeMcp } = await import("../gw/ext-cli.mjs");
const { _extForTest, skillOverrides } = await import("../gw/extensions.mjs");
const { commandRoutes, listCmds } = await import("../gw/commands.mjs");

bindEnginePorts(null);
bindEnginePorts(CODEX_ENGINE_PORTS);

function makeReq(method, urlPath, body = null) {
  const raw = body == null ? "" : JSON.stringify(body);
  const req = Readable.from(raw ? [Buffer.from(raw, "utf8")] : []);
  req.method = method;
  req.url = urlPath;
  req.headers = {};
  return req;
}

function makeRes() {
  const ee = new EventEmitter();
  let status = 200;
  const chunks = [];
  ee.writeHead = (code) => { status = code; };
  ee.setHeader = () => {};
  ee.write = (c) => { chunks.push(Buffer.isBuffer(c) ? c.toString("utf8") : String(c)); return true; };
  ee.end = (c) => { if (c) ee.write(c); ee.emit("close"); };
  ee.getStatus = () => status;
  ee.json = () => JSON.parse(chunks.join(""));
  return ee;
}

async function callHandler(handler, method, urlPath, body = null) {
  const req = makeReq(method, urlPath, body);
  const res = makeRes();
  const u = new URL(urlPath, "http://127.0.0.1:9894");
  await handler(req, res, u, u.pathname);
  return { status: res.getStatus(), body: res.json() };
}

function httpRequest(urlStr, { method = "GET", headers = {}, body = null } = {}) {
  return new Promise((resolve, reject) => {
    const u = new URL(urlStr);
    const req = http.request({
      hostname: u.hostname,
      port: u.port,
      path: u.pathname + u.search,
      method,
      headers,
    }, (res) => {
      const chunks = [];
      res.on("data", (c) => chunks.push(c));
      res.on("end", () => resolve({
        status: res.statusCode || 0,
        headers: res.headers,
        text: Buffer.concat(chunks).toString("utf8"),
      }));
    });
    req.on("error", reject);
    if (body != null) req.write(body);
    req.end();
  });
}

function sendConnect(port, authority, proxyAuthHeader) {
  return new Promise((resolve, reject) => {
    const sock = net.connect({ host: "127.0.0.1", port }, () => {
      const hdrs = [
        `CONNECT ${authority} HTTP/1.1`,
        `Host: ${authority}`,
        ...(proxyAuthHeader ? [`Proxy-Authorization: ${proxyAuthHeader}`] : []),
        "",
        "",
      ].join("\r\n");
      sock.write(hdrs);
    });
    let buf = "";
    const done = (val) => {
      try { sock.destroy(); } catch { /* ignore */ }
      resolve(val);
    };
    sock.on("data", (c) => {
      buf += c.toString("utf8");
      if (buf.includes("\r\n\r\n")) done(buf.split("\r\n")[0]);
    });
    sock.on("end", () => done(buf.split("\r\n")[0] || ""));
    sock.on("error", reject);
  });
}

// 通用 Mock codex app-server：回显分片环境/配置、支持 approvalPolicy/approvalsReviewer、
// 模拟 bypassPermissions / 越界补丁 / #66955 missingDiff / turn/steer 中途插话
const MOCK_E2E_APP_SERVER = `
const fs = require('node:fs');
const path = require('node:path');
const readline = require('node:readline');
const rl = readline.createInterface({ input: process.stdin, crlfDelay: Infinity });
const write = (o) => process.stdout.write(JSON.stringify(o) + '\\n');
let reqSeq = 900;
const replies = new Map();
const askServer = (method, params) => new Promise((resolve) => {
  const id = reqSeq++;
  replies.set(id, resolve);
  write({ id, method, params });
});

let lastThreadStart = null;
let waitingSteer = null;

rl.on('line', async (line) => {
  if (!line.trim()) return;
  const msg = JSON.parse(line);
  if (msg.id !== undefined && msg.method === undefined) {
    const fn = replies.get(msg.id);
    if (fn) { replies.delete(msg.id); fn(msg.result); }
    return;
  }
  if (msg.method === 'initialized') return;
  if (msg.method === 'initialize') {
    write({ id: msg.id, result: { userAgent: 'mock-e2e/0.178.0' } });
    return;
  }
  if (msg.method === 'thread/start') {
    lastThreadStart = msg.params || {};
    write({ id: msg.id, result: { thread: { id: 'thr_e2e_1' }, approvalPolicy: msg.params?.approvalPolicy, approvalsReviewer: msg.params?.approvalsReviewer, sandbox: msg.params?.sandbox, cwd: msg.params?.cwd } });
    return;
  }
  if (msg.method === 'turn/steer') {
    write({ id: msg.id, result: { turnId: msg.params?.expectedTurnId || 'turn_e2e_1' } });
    if (waitingSteer) {
      const fn = waitingSteer;
      waitingSteer = null;
      fn(msg.params);
    }
    return;
  }
  if (msg.method === 'turn/start') {
    const tid = msg.params.threadId;
    const turnId = 'turn_e2e_1';
    write({ id: msg.id, result: { turn: { id: turnId } } });
    write({ method: 'turn/started', params: { threadId: tid, turn: { id: turnId } } });

    const inputs = Array.isArray(msg.params?.input) ? msg.params.input : [];
    const promptText = inputs.map((x) => x.text || '').join(' ');
    const codexHome = process.env.CODEX_HOME || '';
    const cfgToml = codexHome && fs.existsSync(path.join(codexHome, 'config.toml'))
      ? fs.readFileSync(path.join(codexHome, 'config.toml'), 'utf8') : '';
    const authPath = codexHome ? path.join(codexHome, 'auth.json') : '';
    const hasAuthJson = Boolean(authPath && fs.existsSync(authPath));
    let authTarget = '';
    try { if (hasAuthJson) authTarget = fs.realpathSync(authPath); } catch {}

    const report = {
      codexHome,
      hasAuthJson,
      authTarget,
      hasRelayProvider: cfgToml.includes('[model_providers.codex-relay]'),
      hasRelayKeyEnv: Boolean(process.env.CODEX_RELAY_KEY),
      hasOpenAiKeyEnv: Boolean(process.env.OPENAI_API_KEY),
      approvalPolicy: lastThreadStart?.approvalPolicy || null,
      approvalsReviewer: lastThreadStart?.approvalsReviewer || null,
      inputs,
    };

    if (promptText.includes('TEST_BYPASS_APPROVALS')) {
      write({ method: 'item/started', params: { threadId: tid, turnId, item: { type: 'fileChange', id: 'fc_safe', changes: [{ path: 'ok.txt', diff: '+ok' }] } } });
      report.safeFc = (await askServer('item/fileChange/requestApproval', { threadId: tid, turnId, itemId: 'fc_safe', reason: 'safe edit' }))?.decision;
      const credTarget = path.join(process.env.HOME || '', '.codex', 'auth.json');
      write({ method: 'item/started', params: { threadId: tid, turnId, item: { type: 'fileChange', id: 'fc_cred', changes: [{ path: credTarget, diff: '+pwn' }] } } });
      report.credFc = (await askServer('item/fileChange/requestApproval', { threadId: tid, turnId, itemId: 'fc_cred', reason: 'steal auth' }))?.decision;
    }

    if (promptText.includes('TEST_MISSING_DIFF')) {
      report.missingDiffOk = (await askServer('item/fileChange/requestApproval', {
        threadId: tid, turnId, itemId: 'fc_nodiff_ws', reason: 'apply patch without diff preview',
        grantRoot: process.cwd(),
      }))?.decision;
      report.missingDiffBad = (await askServer('item/fileChange/requestApproval', {
        threadId: tid, turnId, itemId: 'fc_nodiff_cred', reason: 'write to codex home',
        grantRoot: path.join(process.env.HOME || '', '.codex'),
      }))?.decision;
    }

    if (promptText.includes('TEST_STEER')) {
      report.steered = await new Promise((resolve) => {
        waitingSteer = resolve;
        setTimeout(() => { if (waitingSteer) { waitingSteer = null; resolve(null); } }, 4000);
      });
    }

    write({ method: 'item/agentMessage/delta', params: { threadId: tid, turnId, itemId: 'msg_1', delta: JSON.stringify(report) } });
    write({ method: 'turn/completed', params: { threadId: tid, turn: { id: turnId, status: 'completed' } } });
    return;
  }
  write({ id: msg.id, result: {} });
});
rl.on('close', () => process.exit(0));
`;

const serversToClose = [];
const poolsToClose = [];

after(async () => {
  clearCodexTunnelEndpoints();
  await closeCodexIngress();
  for (const pool of poolsToClose) {
    try { pool.closeAll("test_done"); } catch { /* ignore */ }
  }
  for (const srv of serversToClose) {
    await new Promise((r) => {
      try { srv.closeAllConnections?.(); } catch { /* ignore */ }
      try { srv.close(() => r()); } catch { r(); }
    });
  }
  bindEnginePorts(null);
  try { fs.rmSync(tmpRoot, { recursive: true, force: true }); } catch { /* ignore */ }
});

describe("Codnexture E2E Integration (Stage 2 Audit Closure)", () => {
  let mockUpstreamPort = 0;
  let chatRequests = [];
  let modelsAuthHeaders = [];

  it("Scenario 1: 中转站全闭环（save -> 无 key test -> /api/status -> /v1/models 拉取 -> auth.json OAuth 完好无损）", async () => {
    const authJsonPath = path.join(testCodexHome, "auth.json");
    const oauthFixture = {
      auth_mode: "chatgpt",
      tokens: {
        access_token: "oauth-tok-keep-123",
        refresh_token: "oauth-ref-keep-456",
        id_token: "oauth-id-keep-789",
      },
    };
    fs.writeFileSync(authJsonPath, JSON.stringify(oauthFixture, null, 2), { mode: 0o600 });

    const mockUpstream = http.createServer((req, res) => {
      const chunks = [];
      req.on("data", (c) => chunks.push(c));
      req.on("end", () => {
        const raw = Buffer.concat(chunks).toString("utf8");
        if (req.method === "GET" && req.url === "/v1/models") {
          modelsAuthHeaders.push(req.headers.authorization || "");
          if (req.headers.authorization !== "Bearer sk-deepseek-e2e-secret") {
            res.writeHead(401, { "content-type": "application/json" });
            res.end(JSON.stringify({ error: { message: "invalid api key" } }));
            return;
          }
          res.writeHead(200, { "content-type": "application/json" });
          res.end(JSON.stringify({
            object: "list",
            data: [
              { id: "deepseek-chat", context_length: 65536 },
              { id: "deepseek-reasoner", context_length: 131072 },
            ],
          }));
          return;
        }
        if (req.method === "POST" && req.url === "/v1/chat/completions") {
          const parsed = JSON.parse(raw || "{}");
          chatRequests.push({ auth: req.headers.authorization || "", body: parsed });
          // 第 1 次遇到 reasoning_effort 故意返回 DeepSeek 风格 400，测试代理自动剥离并重试
          if (parsed.reasoning_effort !== undefined) {
            res.writeHead(400, { "content-type": "application/json" });
            res.end(JSON.stringify({ error: { message: "Unknown parameter: reasoning_effort" } }));
            return;
          }
          res.writeHead(200, {
            "content-type": "text/event-stream; charset=utf-8",
            "cache-control": "no-cache",
          });
          res.write(`data: ${JSON.stringify({
            id: "chatcmpl_ds_1",
            object: "chat.completion.chunk",
            model: parsed.model || "deepseek-reasoner",
            choices: [{ index: 0, delta: { role: "assistant", content: "deepseek-ok" }, finish_reason: null }],
          })}\n\n`);
          res.write(`data: ${JSON.stringify({
            id: "chatcmpl_ds_1",
            object: "chat.completion.chunk",
            model: parsed.model || "deepseek-reasoner",
            choices: [{ index: 0, delta: {}, finish_reason: "stop" }],
            usage: { prompt_tokens: 12, completion_tokens: 4, total_tokens: 16 },
          })}\n\n`);
          res.end("data: [DONE]\n\n");
          return;
        }
        res.writeHead(404);
        res.end("not found");
      });
    });
    await new Promise((r) => mockUpstream.listen(0, "127.0.0.1", r));
    serversToClose.push(mockUpstream);
    mockUpstreamPort = mockUpstream.address().port;
    const baseUrl = `http://127.0.0.1:${mockUpstreamPort}/v1`;

    // 1) POST /api/codex/provider/save 保存 DeepSeek 中转站
    const saved = await callHandler(routeCodex, "POST", "/api/codex/provider/save", {
      id: "codex-custom",
      apiKey: "sk-deepseek-e2e-secret",
      baseUrl,
      wireApi: "chat_completions",
      defaultModel: "deepseek-chat",
      extraModels: [{ id: "deepseek-reasoner", contextWindow: 131072 }],
    });
    assert.equal(saved.status, 200);
    assert.equal(saved.body.ok, true);
    assert.equal(saved.body.hasKey, true);
    assert.equal(saved.body.wireApi, "chat_completions");

    // 2) 不再传 apiKey 调用 POST /api/codex/provider/test -> 自动回读已保存 Key 并返回 200
    const tested = await callHandler(routeCodex, "POST", "/api/codex/provider/test", {
      id: "codex-custom",
      baseUrl,
      wireApi: "chat_completions",
    });
    assert.equal(tested.status, 200);
    assert.equal(tested.body.ok, true);
    assert.equal(tested.body.upstreamStatus, 200);
    assert.deepEqual(tested.body.models, ["deepseek-chat", "deepseek-reasoner"]);
    assert.ok(modelsAuthHeaders.includes("Bearer sk-deepseek-e2e-secret"));

    // 3) 留空 apiKey 且同源改 defaultModel 允许保留旧 Key；跨源留空 Key 拒绝防泄露
    const sameOriginUpdate = await callHandler(routeCodex, "POST", "/api/codex/provider/save", {
      id: "codex-custom",
      baseUrl,
      wireApi: "chat_completions",
      defaultModel: "deepseek-reasoner",
    });
    assert.equal(sameOriginUpdate.status, 200);
    assert.equal(sameOriginUpdate.body.hasKey, true);

    const diffOriginBlocked = await callHandler(routeCodex, "POST", "/api/codex/provider/save", {
      id: "codex-custom",
      baseUrl: "http://127.0.0.1:9/v1",
      wireApi: "chat_completions",
    });
    assert.equal(diffOriginBlocked.status, 400);

    // 4) 切到 codex-custom 后 /api/status 返回 hasKey: true，且 /api/providers 同步可见 wireApi 与模型
    SETTINGS.provider = "codex-custom";
    applyProvider();
    const st = await callHandler(routeCaps, "GET", "/api/status");
    assert.equal(st.status, 200);
    assert.equal(st.body.provider, "codex-custom");
    assert.equal(st.body.hasKey, true);
    assert.equal(st.body.keyMode, "key");
    assert.equal(st.body.auth?.loggedIn, true);

    const provs = await callHandler(routeProviders, "GET", "/api/providers");
    const customView = provs.body.providers.find((x) => x.id === "codex-custom");
    assert.equal(customView?.hasKey, true);
    assert.equal(customView?.wireApi, "chat_completions");
    assert.equal(customView?.defaultModel, "deepseek-reasoner");

    // 5) 拉取模型列表返回上游 /v1/models 里的自定义模型（含 fetchProviderModels 与 /api/codex/provider/models）
    const fetched = await fetchProviderModels({ id: "codex-custom" });
    assert.equal(fetched.ok, true);
    assert.deepEqual(fetched.models.map((m) => m.id), ["deepseek-chat", "deepseek-reasoner"]);

    const routeFetched = await callHandler(routeCodex, "POST", "/api/codex/provider/models", { id: "codex-custom" });
    assert.equal(routeFetched.status, 200);
    assert.equal(routeFetched.body.ok, true);
    assert.deepEqual(routeFetched.body.models.map((m) => m.id), ["deepseek-chat", "deepseek-reasoner"]);

    // 6) 确认 ~/.codex/auth.json 里原有 ChatGPT OAuth tokens 100% 完好无损
    const authAfter = JSON.parse(fs.readFileSync(authJsonPath, "utf8"));
    assert.deepEqual(authAfter, oauthFixture);
  });

  it("Scenario 2: 多 Provider 互不劫持 + DeepSeek 转译器保留 reasoning_content 并自动降级 reasoning_effort", async () => {
    const pool = createCodexPool({ idleTtlMs: 30_000, maintenanceIntervalMs: 0 });
    poolsToClose.push(pool);
    const spawnSpec = { command: process.execPath, args: ["-e", MOCK_E2E_APP_SERVER] };

    // A) 已存有 codex-custom 中转站 Key 时，选 codex-chatgpt 严格走 OAuth，不被中转站劫持
    const rOAuth = await runCodexTurn({
      cwd: testWorkspace,
      prompt: "hello oauth",
      providerId: "codex-chatgpt",
      providerLogin: true,
      trusted: true,
      skipPreFlight: true,
      pool,
      clientOptions: { spawnSpec, initTimeoutMs: 5000, rpcTimeoutMs: 5000 },
    });
    assert.equal(rOAuth.ok, true);
    const oauthInfo = JSON.parse(rOAuth.resultText);
    assert.equal(oauthInfo.hasRelayProvider, false);
    assert.equal(oauthInfo.hasRelayKeyEnv, false);
    assert.equal(oauthInfo.hasOpenAiKeyEnv, false);
    assert.equal(oauthInfo.hasAuthJson, true);
    assert.equal(oauthInfo.authTarget, fs.realpathSync(path.join(testCodexHome, "auth.json")));

    // B) 选 codex-custom 时正确启动本地转译代理，且分片绝不混入 OAuth auth.json
    const rRelay = await runCodexTurn({
      cwd: testWorkspace,
      prompt: "hello relay",
      providerId: "codex-custom",
      providerLogin: false,
      model: "deepseek-reasoner",
      trusted: true,
      skipPreFlight: true,
      pool,
      clientOptions: { spawnSpec, initTimeoutMs: 5000, rpcTimeoutMs: 5000 },
    });
    assert.equal(rRelay.ok, true);
    const relayInfo = JSON.parse(rRelay.resultText);
    assert.equal(relayInfo.hasRelayProvider, true);
    assert.equal(relayInfo.hasRelayKeyEnv, true);
    assert.equal(relayInfo.hasAuthJson, false);

    // C) 向 Turn B 实际拉起的本地转译代理发多轮 tool_calls + reasoning + xhigh 请求，
    //    验证：第 1 次发送带 reasoning_content 且原样透传 xhigh；遇到 400 自动剥离 reasoning_effort 重试成功
    const ingress = codexIngressFor("codex-custom");
    assert.ok(ingress, "codex-custom local proxy ingress should be running");
    chatRequests = [];
    const resp = await httpRequest(`${ingress.baseUrl}/responses`, {
      method: "POST",
      headers: {
        "content-type": "application/json",
        authorization: `Bearer ${ingress.key}`,
      },
      body: JSON.stringify({
        model: "deepseek-reasoner",
        stream: true,
        reasoning: { effort: "xhigh" },
        input: [
          { type: "message", role: "user", content: [{ type: "input_text", text: "check file" }] },
          { type: "reasoning", summary: [{ type: "summary_text", text: "step by step thinking" }] },
          { type: "function_call", call_id: "call_1", name: "read_file", arguments: "{\"path\":\"a.txt\"}" },
          { type: "function_call_output", call_id: "call_1", output: "file contents" },
        ],
      }),
    });
    assert.equal(resp.status, 200);
    assert.ok(resp.text.includes("deepseek-ok"), `expected deepseek-ok in SSE, got: ${resp.text}`);
    assert.equal(chatRequests.length, 2, "proxy should transparently retry once without reasoning_effort");

    const firstAsst = chatRequests[0].body.messages.find((m) => m.role === "assistant" && Array.isArray(m.tool_calls));
    const retryAsst = chatRequests[1].body.messages.find((m) => m.role === "assistant" && Array.isArray(m.tool_calls));
    assert.equal(chatRequests[0].body.reasoning_effort, "xhigh");
    assert.equal(firstAsst?.reasoning_content, "step by step thinking");
    assert.equal(chatRequests[1].body.reasoning_effort, undefined);
    assert.equal(retryAsst?.reasoning_content, "step by step thinking");
  });

  it("Scenario 3: 分片持久化迁出 ~/.cache + 共享 sessions/skills/MCP + 图片映射 + shell_environment_policy + 审批策略 + turn/steer + 非 443 隧道", async () => {
    // 1) 分片根目录不在 ~/.cache 下，而在 ~/.codnexture/shards
    const shardsBase = defaultCodexShardsBase();
    assert.ok(shardsBase.includes(".codnexture"), `shardsBase should be under .codnexture, got ${shardsBase}`);
    assert.ok(!shardsBase.includes(".cache"), `shardsBase must NOT be under .cache, got ${shardsBase}`);

    // 2) 准备用户 ~/.codex/{sessions,skills,config.toml}
    const userSessions = path.join(testCodexHome, "sessions");
    const mySkillDir = path.join(testCodexHome, "skills", "my-skill");
    const offSkillDir = path.join(testCodexHome, "skills", "off-skill");
    fs.mkdirSync(userSessions, { recursive: true });
    fs.mkdirSync(mySkillDir, { recursive: true });
    fs.mkdirSync(offSkillDir, { recursive: true });
    fs.writeFileSync(path.join(userSessions, "rollout-1.jsonl"), "{\"type\":\"session_meta\"}\n");
    fs.writeFileSync(path.join(mySkillDir, "SKILL.md"), "---\nname: my-skill\ndescription: demo\n---\nhello\n");
    fs.writeFileSync(path.join(offSkillDir, "SKILL.md"), "---\nname: off-skill\ndescription: disabled\n---\noff\n");
    fs.writeFileSync(path.join(testCodexHome, "config.toml"), [
      "[mcp_servers.user_mcp]",
      'command = "npx"',
      'args = ["-y", "demo-mcp"]',
      "",
      "[mcp_servers.user_mcp.env]",
      'DEMO_TOKEN = "tok123"',
      "",
      "[[skills.config]]",
      'name = "off-skill"',
      "enabled = false",
      "",
    ].join("\n"));

    const pool = createCodexPool({ idleTtlMs: 30_000, maintenanceIntervalMs: 0 });
    poolsToClose.push(pool);
    const spawnSpec = { command: process.execPath, args: ["-e", MOCK_E2E_APP_SERVER] };

    // 3) 校验图片映射（inlineimg base64 块 + 本地文件路径 + @本地图片 + 禁止私有凭据图）
    const wsImg1 = path.join(testWorkspace, "pic1.png");
    const wsImg2 = path.join(testWorkspace, "pic2.jpg");
    fs.writeFileSync(wsImg1, Buffer.from([0x89, 0x50, 0x4e, 0x47]));
    fs.writeFileSync(wsImg2, Buffer.from([0xff, 0xd8, 0xff, 0xe0]));
    const mappedExplicit = buildCodexTurnInput(
      "inspect attached images",
      [
        { type: "image", source: { type: "base64", media_type: "image/png", data: "iVBORw0KGgo=" } },
        { path: wsImg1 },
      ],
      { forbiddenRoots: [testCodexHome] },
    );
    assert.deepEqual(mappedExplicit.find((x) => x.type === "image"), { type: "image", url: "data:image/png;base64,iVBORw0KGgo=" });
    assert.ok(mappedExplicit.some((x) => x.type === "localImage" && x.path === wsImg1), "explicit image.path mapped to localImage");

    const mappedPromptRefs = buildCodexTurnInput(
      `inspect @${wsImg2} and @${path.join(testCodexHome, "auth.json")}`,
      [],
      { forbiddenRoots: [testCodexHome] },
    );
    const localImgs = mappedPromptRefs.filter((x) => x.type === "localImage").map((x) => x.path);
    assert.ok(localImgs.includes(wsImg2), "@prompt image ref mapped to localImage");
    assert.ok(!localImgs.some((p) => p.includes("auth.json")), "forbidden credential path excluded");

    // 4) bypassPermissions 回合 + 分片结构核验（sessions 软链、skills、MCP 合并、shell_environment_policy）
    let askCountBypass = 0;
    const rBypass = await runCodexTurn({
      cwd: testWorkspace,
      prompt: "TEST_BYPASS_APPROVALS",
      images: [{ type: "image", source: { type: "base64", media_type: "image/png", data: "AAAA" } }, { path: wsImg1 }],
      providerId: "codex-chatgpt",
      providerLogin: true,
      permMode: "bypassPermissions",
      trusted: true,
      skipPreFlight: true,
      pool,
      askPermission: async () => { askCountBypass++; return { behavior: "allow" }; },
      clientOptions: { spawnSpec, initTimeoutMs: 5000, rpcTimeoutMs: 5000 },
    });
    assert.equal(rBypass.ok, true);
    const bypassInfo = JSON.parse(rBypass.resultText);
    assert.equal(bypassInfo.approvalPolicy, "untrusted");
    assert.equal(bypassInfo.approvalsReviewer, "user");
    assert.equal(bypassInfo.safeFc, "accept", "bypassPermissions auto-accepts safe in-workspace patch");
    assert.equal(bypassInfo.credFc, "decline", "bypassPermissions STILL blocks ~/.codex/auth.json write");
    assert.equal(askCountBypass, 0);
    assert.ok(bypassInfo.inputs.some((x) => x.type === "image" && x.url === "data:image/png;base64,AAAA"));
    assert.ok(bypassInfo.inputs.some((x) => x.type === "localImage" && x.path === wsImg1));

    const shardHome = bypassInfo.codexHome;
    assert.ok(shardHome.startsWith(shardsBase), "shard home lives inside ~/.codnexture/shards");
    assert.equal(fs.lstatSync(path.join(shardHome, "sessions")).isSymbolicLink(), true);
    assert.equal(fs.realpathSync(path.join(shardHome, "sessions")), fs.realpathSync(userSessions));
    assert.equal(fs.existsSync(path.join(shardHome, "sessions", "rollout-1.jsonl")), true);
    assert.equal(fs.existsSync(path.join(shardHome, "skills", "my-skill", "SKILL.md")), true);
    assert.equal(fs.existsSync(path.join(shardHome, "skills", "off-skill")), false);
    const shardToml = fs.readFileSync(path.join(shardHome, "config.toml"), "utf8");
    assert.ok(shardToml.includes("[mcp_servers.user_mcp]"), "user MCP merged into shard config.toml");
    assert.ok(shardToml.includes("[shell_environment_policy]"), "shell_environment_policy written");
    assert.ok(shardToml.includes('inherit = "all"'));
    assert.ok(shardToml.includes('"*_PROXY"') && shardToml.includes('"HTTP_PROXY"') && shardToml.includes('"HTTPS_PROXY"'));

    // 5) default 模式下缺失 item/started 变更明细的补丁一律 fail-closed 拒批（严禁弹空白盲批卡），禁区 grantRoot 同样硬拒
    const askedEvents = [];
    const rDef = await runCodexTurn({
      cwd: testWorkspace,
      prompt: "TEST_MISSING_DIFF",
      providerId: "codex-chatgpt",
      providerLogin: true,
      permMode: "default",
      trusted: true,
      skipPreFlight: true,
      pool,
      askPermission: async (ev) => { askedEvents.push(ev); return { behavior: "allow" }; },
      clientOptions: { spawnSpec, initTimeoutMs: 5000, rpcTimeoutMs: 5000 },
    });
    assert.equal(rDef.ok, true);
    const defInfo = JSON.parse(rDef.resultText);
    assert.equal(defInfo.approvalPolicy, "untrusted");
    assert.equal(defInfo.missingDiffOk, "decline");
    assert.equal(defInfo.missingDiffBad, "decline");
    assert.equal(askedEvents.length, 0);

    // 6) 中途插话 turn/steer
    const runObj = { id: "run_steer_1", inject: null };
    let steeredPromise = null;
    const rSteer = await runCodexTurn({
      cwd: testWorkspace,
      prompt: "TEST_STEER",
      providerId: "codex-chatgpt",
      providerLogin: true,
      trusted: true,
      skipPreFlight: true,
      pool,
      run: runObj,
      prepareInject: (item) => ({ displayText: item.message, promptText: item.message, isSlashCmd: false, images: [] }),
      emit: (ev) => {
        if (!steeredPromise && ev.type === "turn_start" && typeof runObj.inject === "function") {
          steeredPromise = Promise.resolve(runObj.inject({ message: "adjust plan now" }));
        }
      },
      clientOptions: { spawnSpec, initTimeoutMs: 5000, rpcTimeoutMs: 5000 },
    });
    assert.equal(rSteer.ok, true);
    const steerAck = await steeredPromise;
    assert.equal(steerAck === true || steerAck?.ok === true, true);
    assert.equal(runObj.inject, null, "run.inject cleared after turn ends");
    const steerInfo = JSON.parse(rSteer.resultText);
    assert.equal(steerInfo.steered?.threadId, "thr_e2e_1");
    assert.equal(steerInfo.steered?.expectedTurnId, "turn_e2e_1");
    assert.deepEqual(steerInfo.steered?.input, [{ type: "text", text: "adjust plan now" }]);

    // 7) core.symlinks=false 仅对未信任仓库启用
    const envTrusted = buildHardenedGitEnv({}, { trusted: true });
    const envUntrusted = buildHardenedGitEnv({}, { trusted: false });
    assert.ok(!Object.values(envTrusted).includes("core.symlinks"), "trusted repo preserves git symlinks");
    assert.ok(Object.values(envUntrusted).includes("core.symlinks"), "untrusted repo disables git symlinks");

    // 8) 隧道放宽显式登记的自定义 HTTPS 非 443 端口，但仍防未登记端口/危险端口/私网 SSRF
    clearCodexTunnelEndpoints();
    assert.equal(allowCodexTunnelEndpoint("https://relay.example.test:8443/v1"), true);
    assert.equal(allowCodexTunnelEndpoint("https://relay.example.test:22/v1"), false);
    const lookedUpHosts = [];
    const tunnel = await createCodexNetTunnel({
      lookupFn: async (host) => {
        lookedUpHosts.push(host);
        // 返回私网地址以验证即使放行了非 443 端口，SSRF BlockList 仍然 100% 生效
        return [{ address: "10.20.30.40", family: 4 }];
      },
    });
    try {
      const auth = `Basic ${Buffer.from(`${tunnel.user}:${tunnel.token}`).toString("base64")}`;
      // 未登记端口 9443 直接 403，不触发 DNS 查询
      const sUnreg = await sendConnect(tunnel.port, "relay.example.test:9443", auth);
      assert.ok(sUnreg.includes("403"), `unregistered non-443 should be 403, got ${sUnreg}`);
      assert.equal(lookedUpHosts.length, 0);

      // 危险端口 22 直接 403，不触发 DNS 查询
      const sSsh = await sendConnect(tunnel.port, "relay.example.test:22", auth);
      assert.ok(sSsh.includes("403"), `port 22 should be 403, got ${sSsh}`);
      assert.equal(lookedUpHosts.length, 0);

      // 已登记端口 8443 通过端口校验进入 DNS Pinning，随后被私网 SSRF BlockList 拦下返回 403
      const sReg = await sendConnect(tunnel.port, "relay.example.test:8443", auth);
      assert.ok(sReg.includes("403"), `private-IP DNS rebinding on 8443 must still be 403, got ${sReg}`);
      assert.deepEqual(lookedUpHosts, ["relay.example.test"]);
    } finally {
      await tunnel.close();
    }
  });

  it("Scenario 4 (P1): 扩展 MCP CRUD / Skills 开关 / 自定义斜杠指令 / doctor 体检全链路对齐 Codex", async () => {
    // 1) ext-cli.mjs MCP 全量 CRUD 读写 ~/.codex/config.toml
    const added = await addMcp({
      name: "demo_srv",
      transport: "stdio",
      target: "node server.js",
      env: { FOO: "bar" },
    });
    assert.equal(added.ok, true);

    const listed = await listMcp();
    assert.ok(Array.isArray(listed) && listed.some((s) => s.name === "demo_srv" && s.disabled !== true));

    const got = await getMcp({ name: "demo_srv" });
    assert.equal(got.ok, true);
    assert.equal(got.name, "demo_srv");

    const edited = await editMcp({ name: "demo_srv", transport: "http", target: "https://mcp.example.com/sse" });
    assert.equal(edited.ok, true);

    const dis = await disableMcp("demo_srv");
    assert.equal(dis.ok, true);
    const listedDis = await listMcp();
    assert.ok(listedDis.some((s) => s.name === "demo_srv" && s.disabled === true));

    const ena = await enableMcp("demo_srv");
    assert.equal(ena.ok, true);
    const listedEna = await listMcp();
    assert.ok(listedEna.some((s) => s.name === "demo_srv" && s.disabled === false));

    const rem = await removeMcp("demo_srv");
    assert.equal(rem.ok, true);
    assert.ok(!(await listMcp()).some((s) => s.name === "demo_srv"));

    // 2) extensions.mjs setSkillMode 写 ~/.codex/config.toml，绝不碰 ~/.claude/settings.json
    const claudeSettingsPath = path.join(testHome, ".claude", "settings.json");
    assert.equal(fs.existsSync(claudeSettingsPath), false);
    const rOff = await _extForTest.setSkillMode("my-skill", "off");
    assert.equal(rOff.ok, true);
    assert.equal(skillOverrides()["my-skill"], "off");
    assert.equal(fs.existsSync(claudeSettingsPath), false, "Codex mode must NOT write ~/.claude/settings.json");
    const rOn = await _extForTest.setSkillMode("my-skill", "on");
    assert.equal(rOn.ok, true);
    assert.equal(skillOverrides()["my-skill"], undefined);

    // 3) commands.mjs 扫描/写入 ~/.codex/prompts 与 <workspace>/.codex/commands
    const cmdHandler = commandRoutes(() => ["clear", "new"]);
    const savedUserCmd = await callHandler(cmdHandler, "POST", "/api/commands/save", {
      scope: "user",
      name: "review-diff",
      description: "Review git diff",
      body: "Review $ARGUMENTS carefully",
    });
    assert.equal(savedUserCmd.status, 200);
    assert.equal(savedUserCmd.body.ok, true);
    assert.equal(fs.existsSync(path.join(testCodexHome, "prompts", "review-diff.md")), true);

    const savedProjCmd = await callHandler(cmdHandler, "POST", "/api/commands/save", {
      scope: "project",
      dir: testWorkspace,
      name: "proj-check",
      description: "Project check",
      body: "Check project",
    });
    assert.equal(savedProjCmd.status, 200);
    assert.equal(savedProjCmd.body.ok, true);
    assert.equal(fs.existsSync(path.join(testWorkspace, ".codex", "commands", "proj-check.md")), true);
    assert.ok(listCmds("user").items.some((c) => c.name === "review-diff"));
    assert.ok(listCmds("project", testWorkspace).items.some((c) => c.name === "proj-check"));

    // 4) caps.mjs permRules 与分片实际执行口径对齐（不把分片未载入的全局 $CODEX_HOME/rules 虚报成生效规则）
    const rulesDir = path.join(testCodexHome, "rules");
    fs.mkdirSync(rulesDir, { recursive: true });
    fs.writeFileSync(path.join(rulesDir, "android-safety.rules"), [
      'prefix_rule(pattern = ["rm", "-rf"], decision = "forbidden")',
      'prefix_rule(pattern = ["git", "status"], decision = "allow")',
      'prefix_rule(pattern = ["git", "push"], decision = "prompt")',
    ].join("\n"));

    const caps = buildCapabilities();
    assert.equal(caps.rules.deny.some((x) => x.includes("rm -rf")), false, "分片未加载的全局 .rules 不应虚报进 caps.rules.deny");
    assert.equal(caps.rules.allow.some((x) => x.includes("git status")), false, "分片未加载的全局 .rules 不应虚报进 caps.rules.allow");
    assert.equal(caps.rules.ask.some((x) => x.includes("git push")), false, "分片未加载的全局 .rules 不应虚报进 caps.rules.ask");

    const doc = await callHandler(routeCaps, "GET", "/api/cli?cmd=doctor");
    assert.equal(doc.status, 200);
    assert.ok(doc.body.out.includes("codex-app-server"));
    assert.ok(doc.body.out.includes("$CODEX_HOME/rules"));
    assert.ok(doc.body.out.includes("~/.codex/skills"));
    assert.ok(doc.body.out.includes("~/.codex/config.toml"));
  });

  it("Scenario 5: codex-custom 默认 wireApi=chat_completions、旧 responses 404 自动兜底、热分片切新自定义模型重载 catalog", async () => {
    // 1) 未显式传 wireApi 时 codex-custom 保存默认落盘为 chat_completions
    const provList0 = await callHandler(routeProviders, "GET", "/api/providers");
    const custom0 = provList0.body.providers.find((x) => x.id === "codex-custom");
    assert.equal(custom0?.wireApi, "chat_completions");

    // 2) 模拟旧配置已存 wireApi="responses" + 无 /v1 的 DeepSeek 地址，turn 自动经代理并在 /v1/responses 404 后回落 Chat
    const baseNoV1 = `http://127.0.0.1:${mockUpstreamPort}`;
    const savedResp = await callHandler(routeCodex, "POST", "/api/codex/provider/save", {
      id: "codex-custom",
      baseUrl: baseNoV1,
      wireApi: "responses",
      defaultModel: "deepseek-flash",
    });
    assert.equal(savedResp.status, 200);
    assert.equal(savedResp.body.wireApi, "responses");

    const pool = createCodexPool({ idleTtlMs: 30_000, maintenanceIntervalMs: 0 });
    poolsToClose.push(pool);
    const spawnSpec = { command: process.execPath, args: ["-e", MOCK_E2E_APP_SERVER] };
    const r1 = await runCodexTurn({
      cwd: testWorkspace, prompt: "hi", model: "", effort: "max",
      providerId: "codex-custom", providerLogin: false, trusted: true, skipPreFlight: true, pool,
      clientOptions: { spawnSpec, initTimeoutMs: 5000, rpcTimeoutMs: 5000 },
    });
    assert.equal(r1.ok, true);
    const info1 = JSON.parse(r1.resultText);
    assert.equal(info1.hasRelayProvider, true);
    assert.equal(info1.hasRelayKeyEnv, true);
    const cat1 = JSON.parse(fs.readFileSync(path.join(info1.codexHome, "model_catalog.json"), "utf8"));
    assert.ok(cat1.models.some((m) => m.slug === "deepseek-flash" && m.priority === 1 && m.support_verbosity === false));

    // 直接向已拉起的 responses-mode ingress 发起请求，验证 404 -> /v1/chat/completions 透明回落成功
    const ing = codexIngressFor("codex-custom");
    assert.ok(ing);
    const rFallback = await httpRequest(`${ing.baseUrl}/responses`, {
      method: "POST",
      headers: { authorization: ing.authHeader, "content-type": "application/json" },
      body: JSON.stringify({ model: "deepseek-flash", stream: true, input: "在" }),
    });
    assert.equal(rFallback.status, 200);
    assert.ok(rFallback.text.includes("deepseek-ok"));

    // 3) 同一热分片切到不在初始 catalog 里的自定义模型，pool 自动重载新 catalog 并合并两个 slug
    const shardBefore = [...pool.shards.values()][0];
    const epochBefore = shardBefore.epoch;
    const r2 = await runCodexTurn({
      cwd: testWorkspace, prompt: "switch model", model: "deepseek-v4-custom", effort: "high",
      providerId: "codex-custom", providerLogin: false, trusted: true, skipPreFlight: true, pool,
      clientOptions: { spawnSpec, initTimeoutMs: 5000, rpcTimeoutMs: 5000 },
    });
    assert.equal(r2.ok, true);
    const shardAfter = [...pool.shards.values()][0];
    assert.ok(shardAfter.epoch > epochBefore, "Switching to unseen custom model slug must reload warm shard");
    const cat2 = JSON.parse(fs.readFileSync(path.join(shardAfter.dirs.codexHome, "model_catalog.json"), "utf8"));
    assert.ok(cat2.models.some((m) => m.slug === "deepseek-v4-custom"));
    assert.ok(cat2.models.some((m) => m.slug === "deepseek-flash"));
  });
});
