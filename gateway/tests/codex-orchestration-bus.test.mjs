// Codex 编排总线、引擎端口、审批协议、斜杠命令、窗口隔离与生命周期钩子回归测试
import { describe, it, after, beforeEach } from "node:test";
import assert from "node:assert/strict";
import fs from "node:fs";
import os from "node:os";
import path from "node:path";
import http from "node:http";
import { spawn, spawnSync } from "node:child_process";
import { fileURLToPath, pathToFileURL } from "node:url";

let ownTmp = null;
if (process.env.CCAPP_TEST !== "1") {
  ownTmp = fs.realpathSync(fs.mkdtempSync(path.join(os.tmpdir(), "codex-orch-test-")));
  process.env.CCAPP_TEST = "1";
  process.env.CCAPP_HOME = path.join(ownTmp, "home");
  process.env.CCAPP_WORKSPACE = path.join(ownTmp, "work");
  fs.mkdirSync(process.env.CCAPP_HOME, { recursive: true });
  fs.mkdirSync(process.env.CCAPP_WORKSPACE, { recursive: true });
}

const HERE = path.dirname(fileURLToPath(import.meta.url));
const GW_DIR = path.resolve(HERE, "..", "gw");
const SERVER_PATH = path.resolve(HERE, "..", "server.mjs");

const { CFG } = await import("../gw/config.mjs");
const {
  authPort,
  bindEnginePorts,
  getEngineName,
  poolPort,
  proxyPort,
  titlePort,
  turnPort,
  usagePort,
} = await import("../gw/engine-port.mjs");
const { CODEX_ENGINE_PORTS } = await import("../gw/engine-codex-adapter.mjs");
const { AGY_ENGINE_PORTS } = await import("../gw/engine-agy-adapter.mjs");
const { CODEX_PRESETS, readCodexAuthBrief, scanCodexLocal } = await import("../gw/engine-catalog.mjs");
const { effectiveAutoCompact, learnWindow, withWindows } = await import("../gw/models.mjs");
const { resolveExecIntent, validateChatRequest } = await import("../gw/run-intent.mjs");
const { handleLocalCommand } = await import("../gw/modelcmd.mjs");
const { SETTINGS } = await import("../gw/settings-store.mjs");
const { bindCapsQueuePort, routeCaps } = await import("../gw/caps.mjs");
const { ask, autoTitle } = await import("../gw/autotitle.mjs");
const { HUMAN_TOOLS, createAcpPermissionHandler } = await import("../gw/run-permissions.mjs");
const { routeRun, startRun } = await import("../gw/run.mjs");
const { RUNS } = await import("../gw/runs.mjs");
const { QUEUE, enqueue, snapshot } = await import("../gw/queue.mjs");
const { routeClaude } = await import("../gw/claude.mjs");
const { PROVIDER } = await import("../gw/providers.mjs");
const { NAMES } = await import("../gw/sessions.mjs");
const { ucKeep, ucPending } = await import("../gw/userconf.mjs");

function clearUserConf() {
  const ucp = ucPending(null);
  if (ucp && !ucp.error && Array.isArray(ucp.rels)) ucKeep(ucp.rels, ucp.ticket);
}

function rebindPorts(ports) {
  bindEnginePorts(null);
  if (ports) bindEnginePorts(ports);
}

function makeMockRes() {
  let status = 0;
  let headers = {};
  let body = "";
  const res = {
    writeHead(code, hdrs = {}) { status = code; headers = hdrs; },
    end(chunk = "") { body += String(chunk || ""); },
    get status() { return status; },
    get headers() { return headers; },
    get text() { return body; },
    json() { return JSON.parse(body || "{}"); },
  };
  return res;
}

function makeJsonReq(method, pathname, bodyObj = {}) {
  const buf = Buffer.from(JSON.stringify(bodyObj));
  const listeners = new Map();
  const req = {
    method,
    url: pathname,
    headers: { "content-type": "application/json" },
    aborted: false,
    complete: true,
    readableEnded: true,
    on(ev, fn) {
      if (!listeners.has(ev)) listeners.set(ev, []);
      listeners.get(ev).push(fn);
      if (ev === "end") {
        queueMicrotask(() => {
          for (const f of listeners.get("data") || []) f(buf);
          for (const f of listeners.get("end") || []) f();
        });
      }
      return req;
    },
    off() { return req; },
    once() { return req; },
  };
  return req;
}

function makeFakeJwt(payload) {
  const h = Buffer.from(JSON.stringify({ alg: "none", typ: "JWT" })).toString("base64url");
  const p = Buffer.from(JSON.stringify(payload)).toString("base64url");
  return `${h}.${p}.sig`;
}

after(() => {
  bindEnginePorts(null);
  QUEUE.length = 0;
  RUNS.clear();
  if (ownTmp) {
    try { fs.rmSync(ownTmp, { recursive: true, force: true }); } catch { /* 测试目录清理失败可忽略 */ }
  }
});

describe("1. CODEX_ENGINE_PORTS 可选钩子与隔离墙契约", () => {
  it("暴露全部 pool/proxy/usage/auth/title 可选钩子，且行为可真实调用", async () => {
    rebindPorts(CODEX_ENGINE_PORTS);
    assert.equal(getEngineName(), "codex");

    // pool hooks
    for (const fn of [
      "compactThread", "revertThread", "archiveThread", "listThreads",
      "onTrimMemory", "evictByAuth", "applySafeMode", "reloadMcpServers",
      "getEngineEpoch", "discoverSkills", "mcpManager",
    ]) {
      assert.equal(typeof poolPort()[fn], "function", `missing pool.${fn}`);
    }
    assert.equal(typeof AGY_ENGINE_PORTS.pool.getEngineEpoch, "function");
    assert.equal(AGY_ENGINE_PORTS.pool.getEngineEpoch(), 1);
    assert.ok(poolPort().getEngineEpoch() >= 1);
    assert.ok(poolPort().mcpManager() === poolPort().mcpManager(), "mcpManager 应返回共享单例");

    // proxy hooks
    for (const fn of ["resetPools", "clearTunnelEndpoints", "allowTunnelEndpoint", "ensureTunnel", "tunnelEnv"]) {
      assert.equal(typeof proxyPort()[fn], "function", `missing proxy.${fn}`);
    }
    assert.equal(proxyPort().allowTunnelEndpoint("https://relay.example.com:8443/v1"), true);
    proxyPort().clearTunnelEndpoints();
    assert.deepEqual(proxyPort().tunnelEnv({ proxyUrl: "http://codex:tok@127.0.0.1:41234" }).NO_PROXY, "127.0.0.1,localhost,::1");

    // usage hooks
    for (const fn of ["shouldPromptCompact", "readRateLimits", "noteRateLimits", "getLastRateLimits"]) {
      assert.equal(typeof usagePort()[fn], "function", `missing usage.${fn}`);
    }
    const sc1 = usagePort().shouldPromptCompact({ contextUsed: 85000, contextWindow: 100000 });
    assert.equal(sc1.shouldCompact, true);
    const sc2 = usagePort().shouldPromptCompact(50000, 100000);
    assert.equal(sc2.shouldCompact, false);

    // auth hooks
    for (const fn of ["readAccountStatus", "refreshRateLimits", "hasApiCredentials", "loadApiCredentials"]) {
      assert.equal(typeof authPort()[fn], "function", `missing auth.${fn}`);
    }
    assert.equal(typeof titlePort().runOneShot, "function");

    // fake client behavior for compactThread / revertThread / archiveThread / listThreads / reloadMcpServers / refreshRateLimits
    const calls = [];
    const fakeClient = {
      isAlive: () => true,
      async threadCompact(p) { calls.push(["compact", p]); return { ok: true, postTokens: 12000 }; },
      async threadTurnsList(p) { calls.push(["turns", p]); return { turns: [{ id: "t1" }, { id: "t2" }, { id: "t3" }] }; },
      async threadRevert(p) { calls.push(["revert", p]); return { reverted: true }; },
      async threadArchive(p) { calls.push(["archive", p]); return { archived: true }; },
      async threadList(p) { calls.push(["list", p]); return { threads: [{ id: "thr_1" }] }; },
      async readRateLimits(p) {
        calls.push(["rl", p]);
        return { accountId: "acct_1", rateLimits: { limitId: "codex", primary: { usedPercent: 42, windowDurationMins: 300, resetsAt: 1800000000 } } };
      },
      async request(method, params) {
        calls.push(["req", method, params]);
        if (method === "mcpServerStatus/list") return { data: [{ name: "docs", status: "running", tools: [] }] };
        return { ok: true };
      },
    };
    const cRes = await poolPort().compactThread({ sessionId: "thr_1", client: fakeClient });
    assert.equal(cRes.ok, true);
    assert.equal(cRes.compacted, true);
    assert.equal(cRes.post, 12000);

    const rRes = await poolPort().revertThread({ sessionId: "thr_1", numTurns: 2, client: fakeClient });
    assert.equal(rRes.ok, true);
    assert.equal(rRes.beforeTurnId, "t2");

    const aRes = await poolPort().archiveThread({ sessionId: "thr_1", client: fakeClient });
    assert.equal(aRes.ok, true);
    assert.equal(aRes.archived, true);

    const lRes = await poolPort().listThreads({ cwd: CFG.workspace, limit: 10, client: fakeClient });
    assert.equal(lRes.ok, true);
    assert.equal(lRes.threads.length, 1);

    const fakePool = { shards: new Map([["s1", { key: "s1", client: fakeClient }]]) };
    const mRes = await poolPort().reloadMcpServers({ pool: fakePool });
    assert.equal(mRes.ok, true);
    assert.equal(mRes.reloaded, 1);
    assert.ok(calls.some((c) => c[0] === "req" && c[1] === "config/mcpServer/reload"));

    const rl = await authPort().refreshRateLimits({ client: fakeClient });
    assert.equal(rl.rateLimits.primary.usedPercent, 42);
    assert.equal(usagePort().getLastRateLimits().rateLimits.primary.usedPercent, 42);

    // title.runOneShot with fake Codex client
    let archivedId = "";
    let closedTitle = false;
    const oneShot = await titlePort().runOneShot({
      prompt: "Summarize",
      systemPrompt: "Return JSON",
      model: "gpt-5.4",
      createClientFn: ({ onNotification }) => ({
        async initialize() { return {}; },
        async threadStart() { return { thread: { id: "thr_title_1" } }; },
        async turnStart() {
          queueMicrotask(() => {
            onNotification("item/agentMessage/delta", { delta: "{\"1\":\"测试标题\"}" });
            onNotification("thread/tokenUsage/updated", { tokenUsage: { last: { inputTokens: 80, outputTokens: 12, cachedInputTokens: 10 } } });
            onNotification("turn/completed", { turn: { status: "completed" } });
          });
          return { turn: { id: "turn_1" } };
        },
        async threadArchive(p) { archivedId = p.threadId; },
        close() { closedTitle = true; },
      }),
    });
    assert.equal(oneShot.text, "{\"1\":\"测试标题\"}");
    assert.equal(oneShot.tin, 80);
    assert.equal(oneShot.tout, 12);
    assert.equal(archivedId, "thr_title_1");
    assert.equal(closedTitle, true);
  });

  it("严格遵守规则 E 引擎隔离墙：所有通用业务模块零直接导入 codex-*.mjs", () => {
    const files = [
      "run.mjs", "run-prepare.mjs", "run-permissions.mjs", "run-intent.mjs",
      "queue.mjs", "models.mjs", "modelcmd.mjs", "autotitle.mjs", "caps.mjs", "engine-port.mjs",
    ];
    for (const f of files) {
      const src = fs.readFileSync(path.join(GW_DIR, f), "utf8");
      assert.equal(/from\s+["']\.\/codex-/.test(src), false, `${f} 违反规则 E 直接导入了 codex-*.mjs`);
    }
    const serverSrc = fs.readFileSync(SERVER_PATH, "utf8");
    assert.equal(/from\s+["']\.\/gw\/codex-/.test(serverSrc), false, "server.mjs 违反规则 E 直接导入了 codex-*.mjs");
  });
});

describe("2. config.mjs 端口默认与 engine-catalog.mjs 凭据/MCP 识别", () => {
  it("CCAPP_ENGINE=codex 时默认端口为 9894，agy 为 9893，CCAPP_PORT 可覆盖", () => {
    const cfgUrl = pathToFileURL(path.join(GW_DIR, "config.mjs")).href;
    const probe = (extraEnv) => {
      const env = { ...process.env, CCAPP_TEST: "1" };
      delete env.CCAPP_PORT;
      delete env.APP_ENGINE;
      delete env.CCAPP_ENGINE;
      Object.assign(env, extraEnv);
      const r = spawnSync(process.execPath, ["--input-type=module", "-e", `const { CFG } = await import(${JSON.stringify(cfgUrl)}); console.log(CFG.port);`], {
        encoding: "utf8",
        env,
      });
      assert.equal(r.status, 0, r.stderr);
      return Number(r.stdout.trim());
    };
    assert.equal(probe({ CCAPP_ENGINE: "codex" }), 9894);
    assert.equal(probe({ CCAPP_ENGINE: "agy" }), 9893);
    assert.equal(probe({ CCAPP_ENGINE: "codex", CCAPP_PORT: "9921" }), 9921);
  });

  it("engine-catalog.mjs: codex-openai 描述指向 api-providers.json，scanCodexLocal 区分 http/stdio，readCodexAuthBrief 严格校验 OAuth 与 JWT", () => {
    assert.match(CODEX_PRESETS["codex-openai"].hint, /api-providers\.json/);
    assert.match(CODEX_PRESETS["codex-openai"].hintEn, /api-providers\.json/);

    const tmpHome = fs.mkdtempSync(path.join(os.tmpdir(), "cat-brief-"));
    const codexDir = path.join(tmpHome, ".codex");
    fs.mkdirSync(codexDir, { recursive: true });
    const prevCodexHome = process.env.CODEX_HOME;
    delete process.env.CODEX_HOME;
    try {
      fs.writeFileSync(path.join(codexDir, "config.toml"), [
        "[mcp_servers.local_stdio]",
        "command = \"npx\"",
        "args = [\"-y\", \"srv\"]",
        "",
        "[mcp_servers.remote_http]",
        "url = \"https://mcp.example.com/sse\"",
      ].join("\n"));
      const scanned = scanCodexLocal(tmpHome);
      const byName = Object.fromEntries(scanned.mcp.map((m) => [m.name, m]));
      assert.equal(byName.local_stdio.transport, "stdio");
      assert.equal(byName.remote_http.transport, "http");

      // 空文件或仅含 API Key 不应判为 ChatGPT OAuth loggedIn
      fs.writeFileSync(path.join(codexDir, "auth.json"), JSON.stringify({ OPENAI_API_KEY: "sk-test-123" }));
      const apiOnly = readCodexAuthBrief(tmpHome);
      assert.equal(apiOnly.loggedIn, false);
      assert.equal(apiOnly.authMethod, "openai-api-key");

      // 非 chatgpt type 即使塞了 tokens 也不应误判为 chatgpt loggedIn
      fs.writeFileSync(path.join(codexDir, "auth.json"), JSON.stringify({ type: "apikey", tokens: { access_token: "x" } }));
      assert.equal(readCodexAuthBrief(tmpHome).loggedIn, false);

      // 合法 ChatGPT OAuth JWT 提取 email 与 plan
      const idTok = makeFakeJwt({ email: "dev@openai.test", "https://api.openai.com/auth": { chatgpt_plan_type: "pro" } });
      fs.writeFileSync(path.join(codexDir, "auth.json"), JSON.stringify({ type: "chatgpt", tokens: { id_token: idTok } }));
      const oauth = readCodexAuthBrief(tmpHome);
      assert.equal(oauth.loggedIn, true);
      assert.equal(oauth.authMethod, "chatgpt");
      assert.equal(oauth.email, "dev@openai.test");
      assert.equal(oauth.plan, "pro");
    } finally {
      if (prevCodexHome === undefined) delete process.env.CODEX_HOME;
      else process.env.CODEX_HOME = prevCodexHome;
      fs.rmSync(tmpHome, { recursive: true, force: true });
    }
  });
});

describe("3. models.mjs WINDOWS 隔离（#4748）与禁用 ~/.claude/settings.json 回读", () => {
  it("按 providerId::modelId 隔离上下文窗口，禁止 codex-relay 合成 200k 污染第三方 64k/128k 模型", () => {
    const relay = { id: "codex-custom", group: "codex", custom: true, nativeModels: false, protocol: "codex-relay" };
    const chatgpt = { id: "codex-chatgpt", group: "codex", nativeModels: true, login: true };

    assert.equal(learnWindow({ modelUsage: { "deepseek-chat": { contextWindow: 200000, maxOutputTokens: 8192 } } }, relay), false);
    assert.equal(learnWindow({ modelUsage: { "shared-model-x": { contextWindow: 200000, maxOutputTokens: 16384 } } }, chatgpt), true);

    const relayView = withWindows([{ id: "shared-model-x", context_window: 0 }], relay);
    assert.equal(relayView[0].context_window, 0, "第三方中转站不得继承 codex-chatgpt 的 200k 窗口");

    const officialView = withWindows([{ id: "shared-model-x", context_window: 0 }], chatgpt);
    assert.equal(officialView[0].context_window, 200000);
  });

  it("Codex 引擎下 effectiveAutoCompact() 不回读 ~/.claude/settings.json", () => {
    const prevWin = SETTINGS.autoCompactWindow;
    SETTINGS.autoCompactWindow = 0;
    const claudeDir = path.join(CFG.home, ".claude");
    const claudeSettings = path.join(claudeDir, "settings.json");
    fs.mkdirSync(claudeDir, { recursive: true });
    fs.writeFileSync(claudeSettings, JSON.stringify({ autoCompactWindow: 150000, autoCompactEnabled: false }));
    try {
      rebindPorts(CODEX_ENGINE_PORTS);
      assert.equal(effectiveAutoCompact(), null);

      rebindPorts(AGY_ENGINE_PORTS);
      assert.equal(effectiveAutoCompact(), 150000);
    } finally {
      SETTINGS.autoCompactWindow = prevWin;
      try { fs.rmSync(claudeSettings, { force: true }); } catch { /* 清理测试 settings.json 失败忽略 */ }
    }
  });
});

describe("4. run-intent.mjs / modelcmd.mjs / caps.mjs / autotitle.mjs Codex 适配", () => {
  it("run-intent.mjs 放行 o3/o4-mini/o1/codex-* 与 none/minimal，并校验 api-providers.json 凭据", () => {
    rebindPorts(CODEX_ENGINE_PORTS);
    const codexP = { id: "codex-openai", group: "codex", nativeModels: true, defaultModel: "gpt-5.4" };
    const effortLevels = () => ["none", "minimal", "low", "medium", "high", "xhigh"];
    for (const [m, e] of [["o3", "minimal"], ["o4-mini", "none"], ["o1", "high"], ["codex-mini-latest", "low"], ["gpt-5.4", "xhigh"]]) {
      const r = resolveExecIntent({ model: m, effort: e }, { P: codexP }, { effortLevels, normalizeEffort: (_, x) => x });
      assert.equal(r.model, m);
      assert.equal(r.effort, e);
    }

    // api-providers.json 凭据校验
    const codexHome = path.join(CFG.home, ".codex");
    fs.mkdirSync(codexHome, { recursive: true });
    const apiFile = path.join(codexHome, "api-providers.json");
    fs.writeFileSync(apiFile, JSON.stringify({
      providers: {
        "codex-openai": { provider_id: "codex-openai", auth_mode: "apikey", api_key: "sk-live-codex-test" },
      },
    }));
    try {
      const err = validateChatRequest({ message: "hello" }, {
        pk: { P: codexP, sid0: null, pdef0: null },
        queueLength: 0,
        keyOfProvider: () => "",
      });
      assert.equal(err, null, "存在 api-providers.json 凭据时 validateChatRequest 应放行");
    } finally {
      try { fs.rmSync(apiFile, { force: true }); } catch { /* 清理测试凭据失败忽略 */ }
    }
  });

  it("modelcmd.mjs 在 Codex 模式下拒绝 /effort max 且不将 highest/xhigh 映射到 max", async () => {
    rebindPorts(CODEX_ENGINE_PORTS);
    const prevEff = SETTINGS.effort;
    let outText = "";
    try {
      await handleLocalCommand("effort", "max", (txt) => { outText = txt; return txt; }, null);
      assert.notEqual(SETTINGS.effort, "max");
      assert.match(outText, /max/);
      assert.doesNotMatch(outText, /思考强度已设为 \*\*max\*\*/);
    } finally {
      SETTINGS.effort = prevEff;
    }
  });

  it("caps.mjs 在 Codex 下区分 http/stdio MCP，且 auth status 与 auto-mode 返回真实状态而非版本号", async () => {
    const codexDir = path.join(CFG.home, ".codex");
    fs.mkdirSync(codexDir, { recursive: true });
    const cfgToml = path.join(codexDir, "config.toml");
    fs.writeFileSync(cfgToml, [
      "[mcp_servers.git_stdio]",
      "command = \"uvx\"",
      "[mcp_servers.docs_http]",
      "url = \"https://docs.example.com/mcp\"",
    ].join("\n"));
    try {
      bindCapsQueuePort(() => ({ busy: false, queued: 0, held: 0 }));
      rebindPorts({
        ...CODEX_ENGINE_PORTS,
        auth: {
          ...CODEX_ENGINE_PORTS.auth,
          readAccountStatus: async () => ({
            loggedIn: true,
            authMode: "chatgpt",
            email: "caps@codex.test",
            plan: "plus",
            providerId: "codex-chatgpt",
            api: { configured: false },
          }),
        },
      });
      const callCli = async (cmd) => {
        const res = makeMockRes();
        const u = new URL(`http://127.0.0.1/api/cli?cmd=${encodeURIComponent(cmd)}`);
        await routeCaps({ method: "GET", url: u.pathname + u.search, headers: {} }, res, u, "/api/cli");
        return res.json();
      };

      const mcp = await callCli("mcp list");
      assert.equal(mcp.code, 0);
      assert.match(mcp.out, /git_stdio\tstdio\tenabled/);
      assert.match(mcp.out, /docs_http\thttp\tenabled/);

      const auth = await callCli("auth status");
      assert.equal(auth.code, 0);
      assert.match(auth.out, /authMode: chatgpt/);
      assert.match(auth.out, /email: caps@codex\.test/);
      assert.match(auth.out, /plan: plus/);

      const autoMode = await callCli("auto-mode");
      assert.equal(autoMode.code, 0);
      assert.match(autoMode.out, /permissionMode:/);
      assert.match(autoMode.out, /effectiveMode:/);
      assert.match(autoMode.out, /safeMode:/);
      assert.match(autoMode.out, /approvalPolicy:/);
    } finally {
      try { fs.rmSync(cfgToml, { force: true }); } catch { /* 清理测试 config.toml 失败忽略 */ }
      clearUserConf();
    }
  });

  it("autotitle.mjs 在 Codex 引擎下不再硬短路，经 titlePort().runOneShot 生成标题", async () => {
    let seenArgs = null;
    rebindPorts({
      ...CODEX_ENGINE_PORTS,
      title: {
        ...CODEX_ENGINE_PORTS.title,
        runOneShot: async (opts) => {
          seenArgs = opts;
          return { text: "{\"1\":\"修复路由测试\"}", tin: 50, tout: 10, tcache: 0 };
        },
      },
    });
    const r = await ask("起个标题", { provider: { id: "codex-chatgpt", group: "codex", login: true, defaultModel: "gpt-5.4" }, model: "gpt-5.4" });
    assert.equal(r.error, undefined);
    assert.equal(r.text, "{\"1\":\"修复路由测试\"}");
    assert.equal(seenArgs.model, "gpt-5.4");
    assert.equal(typeof autoTitle, "function");
    assert.ok(NAMES !== null);
  });
});

describe("5. run-prepare.mjs + run.mjs 参数透传、/compact 与 Codex 原生斜杠命令", () => {
  beforeEach(() => {
    QUEUE.length = 0;
    RUNS.clear();
  });

  it("run.mjs 透传 trusted/logDir/diffDir/rawPrompt/env/extraEnv/addDirs/allowedTools/disallowedTools/media 至 runTurn", async () => {
    const fakeBin = path.join(CFG.home, ".codnexture", "bin", "codex");
    fs.mkdirSync(path.dirname(fakeBin), { recursive: true });
    fs.writeFileSync(fakeBin, "#!/bin/sh\nexit 0\n", { mode: 0o755 });
    const prevCodexBin = process.env.CCAPP_CODEX_BIN;
    process.env.CCAPP_CODEX_BIN = fakeBin;

    let captured = null;
    rebindPorts({
      ...CODEX_ENGINE_PORTS,
      auth: {
        ...CODEX_ENGINE_PORTS.auth,
        listModels: async () => [],
      },
      turn: {
        ...CODEX_ENGINE_PORTS.turn,
        runTurn: async (opts) => {
          captured = opts;
          opts.emit?.({ type: "init", sessionId: "thr_pass_1" });
          return { ok: true, sessionId: "thr_pass_1", resultText: "done", durationMs: 5 };
        },
      },
    });
    clearUserConf();
    const { onPublish } = await import("../gw/bus.mjs");
    const offCard = onPublish((ev) => {
      if (ev.type === "perm_request" && (ev.tool === "UserConfig" || ev.tool === "ProjectConfig")) {
        const r = RUNS.get(ev.runId);
        r?.pending?.get(ev.id)?.resolve({ behavior: "allow" });
      }
    });
    try {
      await startRun({
        id: "r_pass_1",
        message: "check params",
        sessionId: null,
        follow: null,
        cid: null,
        addDirs: [CFG.workspace],
        allowedTools: ["Read"],
        disallowedTools: ["Bash"],
        at: Date.now(),
      });
      assert.ok(captured, "应调用 turnPort().runTurn");
      assert.equal(captured.trusted, true);
      assert.match(captured.logDir, /codex-artifacts/);
      assert.match(captured.diffDir, /codex-artifacts/);
      assert.equal(captured.rawPrompt, "check params");
      assert.ok(captured.env && typeof captured.env === "object");
      assert.ok(Array.isArray(captured.addDirs));
      assert.ok(captured.allowedTools.includes("Read"));
      assert.ok(captured.disallowedTools.includes("Bash"));
      assert.ok(Array.isArray(captured.media));
    } finally {
      offCard();
      if (prevCodexBin === undefined) delete process.env.CCAPP_CODEX_BIN;
      else process.env.CCAPP_CODEX_BIN = prevCodexBin;
    }
  });

  it("Codex /compact（手动与自动/空闲）调用 poolPort().compactThread 并发出 compacting/compacted，不走 runTurn", async () => {
    const fakeBin = path.join(CFG.home, ".codnexture", "bin", "codex");
    fs.mkdirSync(path.dirname(fakeBin), { recursive: true });
    fs.writeFileSync(fakeBin, "#!/bin/sh\nexit 0\n", { mode: 0o755 });
    const prevCodexBin = process.env.CCAPP_CODEX_BIN;
    process.env.CCAPP_CODEX_BIN = fakeBin;

    let runTurnCalls = 0;
    const compactCalls = [];
    const revertCalls = [];
    rebindPorts({
      ...CODEX_ENGINE_PORTS,
      turn: {
        ...CODEX_ENGINE_PORTS.turn,
        runTurn: async (opts) => {
          runTurnCalls++;
          return { ok: true, sessionId: opts.sessionId || "thr_c1", resultText: `plan=${opts.planMode}:${opts.prompt}`, durationMs: 2 };
        },
      },
      pool: {
        ...CODEX_ENGINE_PORTS.pool,
        compactThread: async (opts) => {
          compactCalls.push(opts);
          return { ok: true, compacted: true, post: 18000, summary: "Compacted OK" };
        },
        revertThread: async (opts) => {
          revertCalls.push(opts);
          return { ok: true, reverted: true };
        },
        discoverSkills: () => [{ name: "tdd", scope: "repo", description: "Test driven" }],
      },
      auth: {
        ...CODEX_ENGINE_PORTS.auth,
        listModels: async () => [],
        readAccountStatus: async () => ({ loggedIn: true, authMode: "chatgpt", email: "s@codex.test" }),
      },
    });

    const events = [];
    const { onPublish } = await import("../gw/bus.mjs");
    const off = onPublish((ev) => {
      events.push(ev);
      if (ev.type === "perm_request" && (ev.tool === "UserConfig" || ev.tool === "ProjectConfig")) {
        const r = RUNS.get(ev.runId);
        r?.pending?.get(ev.id)?.resolve({ behavior: "allow" });
      }
    });
    clearUserConf();
    try {
      await startRun({ id: "r_cmp_manual", message: "/compact", sessionId: "thr_c1", cwd: CFG.workspace, at: Date.now() });
      await startRun({ id: "r_cmp_auto", message: "/compact", sessionId: "thr_c1", cwd: CFG.workspace, auto: "autocompact", preCompactCtx: 165000, at: Date.now() });
      await startRun({ id: "r_cmp_idle", message: "/compact", sessionId: "thr_c1", cwd: CFG.workspace, auto: "idle", preCompactCtx: 210000, at: Date.now() });
      assert.equal(runTurnCalls, 0, "/compact 绝不可发往 turn/start");
      assert.equal(compactCalls.length, 3);
      assert.ok(events.some((e) => e.type === "compacting" && e.trigger === "manual"));
      assert.ok(events.some((e) => e.type === "compacted" && e.trigger === "autocompact" && e.pre === 165000 && e.post === 18000));
      assert.ok(events.some((e) => e.type === "compacted" && e.trigger === "idle" && e.pre === 210000));

      // /undo 已停用（避免本地与引擎历史脱钩），绝不直接调用 revertThread
      await startRun({ id: "r_undo", message: "/undo 2", sessionId: "thr_c1", cwd: CFG.workspace, at: Date.now() });
      assert.equal(revertCalls.length, 0);

      await startRun({ id: "r_skills", message: "/skills", sessionId: "thr_c1", cwd: CFG.workspace, at: Date.now() });
      await startRun({ id: "r_mcp", message: "/mcp", sessionId: "thr_c1", cwd: CFG.workspace, at: Date.now() });
      await startRun({ id: "r_status", message: "/status", sessionId: "thr_c1", cwd: CFG.workspace, at: Date.now() });
      const prevMode = SETTINGS.permissionMode;
      SETTINGS.permissionMode = "default";
      await startRun({ id: "r_plan", message: "/plan", sessionId: "thr_c1", cwd: CFG.workspace, at: Date.now() });
      assert.equal(SETTINGS.permissionMode, "plan");
      await startRun({ id: "r_plan2", message: "/plan", sessionId: "thr_c1", cwd: CFG.workspace, at: Date.now() });
      assert.equal(SETTINGS.permissionMode, "default");
      SETTINGS.permissionMode = prevMode;
      assert.equal(runTurnCalls, 0);
    } finally {
      off();
      if (prevCodexBin === undefined) delete process.env.CCAPP_CODEX_BIN;
      else process.env.CCAPP_CODEX_BIN = prevCodexBin;
    }
  });
});

describe("6. run-permissions.mjs 与 /api/perm/answer 协议（C1-01 / C1-09）", () => {
  it("HUMAN_TOOLS 包含 Codex 交互工具，透传 serverEpoch/answers/action/content 并校验 stale_epoch", async () => {
    rebindPorts(CODEX_ENGINE_PORTS);
    assert.ok(HUMAN_TOOLS.has("item/tool/requestUserInput"));
    assert.ok(HUMAN_TOOLS.has("mcpServer/elicitation/request"));
    assert.ok(HUMAN_TOOLS.has("item/permissions/requestApproval"));

    const emitted = [];
    const run = { id: "r_perm_1", sessionId: "thr_p1", permMode: "default", log: [], aborted: false, ended: false };
    RUNS.set(run.id, run);
    const port = {
      runTag: () => "[r_perm_1]",
      publishState: () => {},
      holdLane: () => {},
      setPermMode: () => {},
      abortRun: () => {},
      permView: (p) => p,
    };
    const handler = createAcpPermissionHandler({ run, emit: (e) => emitted.push(e), allowed: [], disallowed: [], port, waitMs: 5000 });

    // 1) item/tool/requestUserInput: 不带 answersUnsupported，且带 serverEpoch=7
    const p1 = handler({
      tool: "item/tool/requestUserInput",
      input: { questions: [{ id: "q1", question: "Pick env" }] },
      hasAlways: false,
      serverEpoch: 7,
    });
    const reqEv1 = emitted.find((e) => e.type === "perm_request");
    assert.equal(reqEv1.serverEpoch, 7);
    assert.equal(reqEv1.answersUnsupported, undefined);

    // 错 epoch 应返回 409 stale_epoch
    const resStale = makeMockRes();
    await routeRun(makeJsonReq("POST", "/api/perm/answer", { runId: run.id, id: reqEv1.id, behavior: "allow", serverEpoch: 5 }), resStale, new URL("http://127.0.0.1/api/perm/answer"), "/api/perm/answer");
    assert.equal(resStale.status, 409);
    assert.equal(resStale.json().error, "stale_epoch");

    // 正确 epoch + hasAlways=false 时，即使请求传 decision: "allow_always"，服务端也必须钳位 always=false（防会话级提权）
    const resOk1 = makeMockRes();
    await routeRun(
      makeJsonReq("POST", "/api/perm/answer", {
        runId: run.id,
        id: reqEv1.id,
        decision: "allow_always",
        serverEpoch: 7,
        answers: { q1: { answers: ["prod"] } },
      }),
      resOk1,
      new URL("http://127.0.0.1/api/perm/answer"),
      "/api/perm/answer",
    );
    assert.equal(resOk1.status, 200);
    const out1 = await p1;
    assert.equal(out1.behavior, "allow");
    assert.equal(out1.always, false);
    assert.deepEqual(out1.answers, { q1: { answers: ["prod"] } });

    // 1b) hasAlways=true 时，decision: "allow_always" 正常保留 always=true
    const p1b = handler({
      tool: "ApplyPatch",
      input: { path: "app.js" },
      hasAlways: true,
      serverEpoch: 7,
    });
    const reqEv1b = emitted.filter((e) => e.type === "perm_request")[1];
    const resOk1b = makeMockRes();
    await routeRun(
      makeJsonReq("POST", "/api/perm/answer", {
        runId: run.id,
        id: reqEv1b.id,
        decision: "allow_always",
        serverEpoch: 7,
      }),
      resOk1b,
      new URL("http://127.0.0.1/api/perm/answer"),
      "/api/perm/answer",
    );
    assert.equal(resOk1b.status, 200);
    const out1b = await p1b;
    assert.equal(out1b.behavior, "allow");
    assert.equal(out1b.always, true);

    // 2) mcpServer/elicitation/request: action + content，不带 serverEpoch（AGY 向后兼容）
    const p2 = handler({
      tool: "mcpServer/elicitation/request",
      input: { requestedSchema: { properties: { env: { type: "string" } } } },
      serverEpoch: 7,
    });
    const reqEv2 = emitted.filter((e) => e.type === "perm_request")[2];
    const resOk2 = makeMockRes();
    await routeRun(
      makeJsonReq("POST", "/api/perm/answer", {
        runId: run.id,
        id: reqEv2.id,
        action: "accept",
        content: { env: "staging" },
      }),
      resOk2,
      new URL("http://127.0.0.1/api/perm/answer"),
      "/api/perm/answer",
    );
    assert.equal(resOk2.status, 200);
    const out2 = await p2;
    assert.equal(out2.behavior, "allow");
    assert.equal(out2.action, "accept");
    assert.deepEqual(out2.content, { env: "staging" });

    RUNS.delete(run.id);
  });
});

describe("7. queue.mjs snapshot(bootId/engineEpoch)、safeMode 联动与异步 turn/steer 失败回队", () => {
  beforeEach(() => {
    QUEUE.length = 0;
    RUNS.clear();
  });

  it("snapshot 携带稳定 bootId 与实时 engineEpoch，safeMode 调用 poolPort().applySafeMode", async () => {
    let epoch = 3;
    const safeCalls = [];
    rebindPorts({
      ...CODEX_ENGINE_PORTS,
      pool: {
        ...CODEX_ENGINE_PORTS.pool,
        getEngineEpoch: () => epoch,
        applySafeMode: (on) => safeCalls.push(on),
      },
    });
    const s1 = snapshot();
    assert.ok(typeof s1.bootId === "string" && s1.bootId.length > 0);
    assert.equal(s1.engineEpoch, 3);
    epoch = 4;
    const s2 = snapshot();
    assert.equal(s2.bootId, s1.bootId);
    assert.equal(s2.engineEpoch, 4);

    await routeClaude(makeJsonReq("POST", "/api/safe-mode", { on: true }), makeMockRes(), new URL("http://127.0.0.1/api/safe-mode"), "/api/safe-mode");
    await routeClaude(makeJsonReq("POST", "/api/safe-mode", { on: false }), makeMockRes(), new URL("http://127.0.0.1/api/safe-mode"), "/api/safe-mode");
    assert.deepEqual(safeCalls, [true, false]);
  });

  it("异步 run.inject (Codex turn/steer) 返回 Promise<{ ok: false }> 时自动重新入队到队首不丢消息", async () => {
    rebindPorts(CODEX_ENGINE_PORTS);
    let injectCalls = 0;
    const fakeRun = {
      id: "r_live_1",
      sessionId: "thr_steer_1",
      lane: "s:thr_steer_1",
      idle: false,
      ended: false,
      aborted: false,
      exec: { provider: PROVIDER.id, model: "gpt-5.4", effort: "" },
      inject: async () => {
        injectCalls++;
        return { ok: false, error: "turn_already_completing" };
      },
    };
    RUNS.set(fakeRun.id, fakeRun);
    try {
      const item = enqueue({
        message: "follow up steer",
        sessionId: "thr_steer_1",
        mode: "inject",
        provider: PROVIDER.id,
        model: "gpt-5.4",
        internal: true,
      });
      assert.ok(item);
      assert.equal(injectCalls, 1, "应调用异步 run.inject (turn/steer)");
      assert.equal(item.injected, true, "异步 steer 返回 Promise 时先标记 injected=true");
      await new Promise((r) => setTimeout(r, 40));
      assert.equal(item.injected, false, "异步 steer 失败后应将 injected 置回 false");
      assert.equal(QUEUE[0]?.id, item.id, "异步 steer 失败后条目必须回到 QUEUE 队首而非静默丢失");
    } finally {
      RUNS.delete(fakeRun.id);
      QUEUE.length = 0;
    }
  });
});

describe("8. gateway/server.mjs Codex 启动契约与鉴权生命周期端点", () => {
  it("Codex 模式跳过 startCcVerified，绑定真实 refreshRateLimits，并提供受鉴权的 trim-memory / network-reset 与 SSE hello bootId/engineEpoch", async () => {
    const serverSrc = fs.readFileSync(SERVER_PATH, "utf8");
    assert.match(serverSrc, /APP_ENGINE !== "codex"[\s\S]*startCcVerified\(\)/);
    assert.match(serverSrc, /authPort\(\)\.refreshRateLimits/);

    const tmpRoot = fs.mkdtempSync(path.join(os.tmpdir(), "codex-srv-boot-"));
    const home = path.join(tmpRoot, "home");
    const work = path.join(tmpRoot, "work");
    fs.mkdirSync(home, { recursive: true });
    fs.mkdirSync(work, { recursive: true });
    const port = 19894 + Math.floor(Math.random() * 500);
    const tok = "a1b2c3d4e5f60718293a4b5c6d7e8f90a1b2c3d4e5f60718293a4b5c6d7e8f90";
    fs.writeFileSync(path.join(home, ".gateway-token"), tok + "\n", { mode: 0o600 });
    const child = spawn(process.execPath, [SERVER_PATH, String(port)], {
      env: {
        ...process.env,
        CCAPP_TEST: "1",
        CCAPP_ENGINE: "codex",
        APP_ENGINE: "codex",
        CCAPP_HOME: home,
        HOME: home,
        CCAPP_WORKSPACE: work,
        CCAPP_PORT: String(port),
        CCAPP_UI_HOST: "127.0.0.1",
      },
      stdio: ["ignore", "pipe", "pipe"],
    });
    const reqJson = (method, p, body = {}, withAuth = true) => new Promise((resolve, reject) => {
      const payload = method === "POST" ? JSON.stringify(body) : "";
      const req = http.request({
        host: "127.0.0.1",
        port,
        path: p,
        method,
        headers: {
          ...(withAuth ? { "x-cc-token": tok, origin: `http://127.0.0.1:${port}` } : {}),
          ...(method === "POST" ? { "content-type": "application/json", "content-length": Buffer.byteLength(payload) } : {}),
        },
      }, (res) => {
        let data = "";
        res.on("data", (c) => { data += c; });
        res.on("end", () => {
          try { resolve({ status: res.statusCode, json: JSON.parse(data || "{}") }); }
          catch { resolve({ status: res.statusCode, text: data }); }
        });
      });
      req.on("error", reject);
      if (payload) req.write(payload);
      req.end();
    });

    try {
      // 等待监听就绪
      let ready = false;
      for (let i = 0; i < 60; i++) {
        try {
          const r = await reqJson("GET", "/api/state", {}, true);
          if (r.status === 200) { ready = true; break; }
        } catch { /* 尚未就绪继续轮询 */ }
        await new Promise((r) => setTimeout(r, 100));
      }
      assert.equal(ready, true, "Codex server.mjs 未在 6s 内启动就绪");

      // 未鉴权必须拒绝
      const unauth = await reqJson("POST", "/api/codex/trim-memory", { level: "background" }, false);
      assert.equal(unauth.status, 403);

      // 4 条受鉴权生命周期路径均可正常响应
      for (const ep of ["/api/codex/trim-memory", "/api/lifecycle/trim-memory"]) {
        const r = await reqJson("POST", ep, { level: "background" }, true);
        assert.equal(r.status, 200, `${ep} 应返回 200`);
        assert.equal(r.json.ok, true);
        assert.ok(r.json.engineEpoch >= 1);
      }
      for (const ep of ["/api/codex/network-reset", "/api/lifecycle/network-reset"]) {
        const r = await reqJson("POST", ep, { reason: "wifi_to_5g" }, true);
        assert.equal(r.status, 200, `${ep} 应返回 200`);
        assert.equal(r.json.ok, true);
        assert.equal(r.json.reason, "wifi_to_5g");
      }

      // /api/state 与 /api/events hello 含 bootId 与 engineEpoch
      const st = await reqJson("GET", "/api/state", {}, true);
      assert.equal(st.status, 200);
      assert.ok(typeof st.json.bootId === "string" && st.json.bootId.length > 0);
      assert.ok(st.json.engineEpoch >= 1);

      const hello = await new Promise((resolve, reject) => {
        const req = http.request({
          host: "127.0.0.1",
          port,
          path: "/api/events",
          method: "GET",
          headers: { "x-cc-token": tok, origin: `http://127.0.0.1:${port}` },
        }, (res) => {
          let buf = "";
          res.on("data", (chunk) => {
            buf += String(chunk || "");
            const m = /data: (\{[^\n]+\})\n/.exec(buf);
            if (m) {
              req.destroy();
              resolve(JSON.parse(m[1]));
            }
          });
        });
        req.on("error", reject);
        req.end();
      });
      assert.equal(hello.type, "hello");
      assert.equal(hello.bootId, st.json.bootId);
      assert.ok(hello.engineEpoch >= 1);
    } finally {
      try { child.kill("SIGTERM"); } catch { /* 进程已退出忽略 */ }
      await new Promise((r) => setTimeout(r, 150));
      try { fs.rmSync(tmpRoot, { recursive: true, force: true }); } catch { /* 清理临时目录失败忽略 */ }
    }
  });
});
