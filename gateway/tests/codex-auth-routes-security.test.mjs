import { describe, it, after } from "node:test";
import assert from "node:assert/strict";
import fs from "node:fs";
import http from "node:http";
import os from "node:os";
import path from "node:path";
import { Readable } from "node:stream";

let ownTmp = null;
process.env.APP_ENGINE = "codex";
if (process.env.CCAPP_TEST !== "1") {
  ownTmp = fs.realpathSync(fs.mkdtempSync(path.join(os.tmpdir(), "codex-auth-sec-test-")));
  process.env.CCAPP_TEST = "1";
  process.env.CCAPP_HOME = path.join(ownTmp, "home");
  process.env.CCAPP_WORKSPACE = path.join(ownTmp, "work");
  fs.mkdirSync(process.env.CCAPP_HOME, { recursive: true });
  fs.mkdirSync(process.env.CCAPP_WORKSPACE, { recursive: true });
}

const { CFG } = await import("../gw/config.mjs");
const { NEXT } = await import("../gw/http.mjs");
const { bindEnginePorts } = await import("../gw/engine-port.mjs");
const { CODEX_ENGINE_PORTS } = await import("../gw/engine-codex-adapter.mjs");
const { providerById } = await import("../gw/providers.mjs");
const { DEFAULT_CODEX_POOL, syncShardAuthBack } = await import("../gw/codex-pool.mjs");
const { createCodexNetTunnel } = await import("../gw/codex-tunnel.mjs");
const { noteCodexRateLimits } = await import("../gw/codex-usage.mjs");
const {
  DEVICE_LOGIN_STATES,
  clearCodexCredentials,
  clearDeviceCodeLoginFlows,
  defaultCodexHome,
  loadCodexApiCredentials,
  pollDeviceCodeLogin,
  readCodexAccountStatus,
  saveCodexApiCredentials,
  startDeviceCodeLogin,
} = await import("../gw/codex-auth.mjs");
const { handleCodexRoutes, resolveAuthClient } = await import("../gw/codex-routes.mjs");

const tmpDirs = [];
function mkTmp(prefix = "codex-auth-sec-") {
  const d = fs.mkdtempSync(path.join(os.tmpdir(), prefix));
  tmpDirs.push(d);
  return d;
}

after(() => {
  bindEnginePorts(null);
  clearDeviceCodeLoginFlows();
  for (const d of tmpDirs) fs.rmSync(d, { recursive: true, force: true });
  if (ownTmp) fs.rmSync(ownTmp, { recursive: true, force: true });
});

async function callRoute(method, urlPath, bodyObj = null) {
  const payload = bodyObj == null ? "" : JSON.stringify(bodyObj);
  const req = Readable.from(payload ? [Buffer.from(payload)] : []);
  req.method = method;
  req.url = urlPath;
  req.headers = { "content-type": "application/json" };

  let statusCode = 0;
  let rawBody = "";
  const res = {
    writeHead(code) { statusCode = code; },
    end(chunk = "") { rawBody += String(chunk); },
  };
  const u = new URL(urlPath, "http://127.0.0.1");
  const ret = await handleCodexRoutes(req, res, u, u.pathname);
  return {
    next: ret === NEXT,
    status: statusCode,
    body: rawBody ? JSON.parse(rawBody) : null,
  };
}

describe("Codex Auth, Logout Anti-Revival & Provider Route Security", () => {
  it("resolveAuthClient strictly ignores relay/API-Key shards and selects only isOAuthShard", async () => {
    DEFAULT_CODEX_POOL.shards.clear();
    let relayStartCalls = 0;
    const relayClient = {
      isAlive: () => true,
      accountLoginStart: async () => { relayStartCalls++; return {}; },
    };
    const oauthClient = {
      isAlive: () => true,
      accountLoginStart: async () => ({ loginId: "ok" }),
    };

    DEFAULT_CODEX_POOL.shards.set("relay-shard", {
      key: "relay-shard",
      providerKey: "codex-custom",
      isOAuthShard: false,
      state: "READY",
      client: relayClient,
    });

    try {
      const none = await resolveAuthClient({ allowColdStart: false });
      assert.equal(none.client, null, "must NOT grab relay/API-Key shard");
      assert.equal(relayStartCalls, 0);

      DEFAULT_CODEX_POOL.shards.set("oauth-shard", {
        key: "oauth-shard",
        providerKey: "codex-chatgpt",
        isOAuthShard: true,
        authListenerAttached: true,
        state: "READY",
        client: oauthClient,
      });

      const found = await resolveAuthClient({ allowColdStart: false });
      assert.equal(found.client, oauthClient);
    } finally {
      DEFAULT_CODEX_POOL.shards.clear();
    }
  });

  it("readCodexAccountStatus rejects API-Key accounts as chatgpt OAuth, separates oauth/api fields, short-circuits /api/login/start, and forwards rate limits", async () => {
    bindEnginePorts(null);
    bindEnginePorts(CODEX_ENGINE_PORTS);
    clearDeviceCodeLoginFlows();
    const isolatedHome = mkTmp("acct-status-");

    try {
      saveCodexApiCredentials({
        codexHome: isolatedHome,
        providerId: "codex-custom",
        apiKey: "sk-proj-apikey1234567890abcdef",
        baseUrl: "https://relay.example.com/v1",
        wireApi: "chat_completions",
      });

      // API Key 账户即使携带 email 与 id，也绝不能被判为 ChatGPT OAuth 已登录
      const apiKeyAccountClient = {
        accountRead: async () => ({ account: { type: "apiKey", email: "api@corp.example", id: "acc_api_1" } }),
        accountLoginStart: async () => ({
          loginId: "dev-strict-1",
          userCode: "WXYZ-1234",
          verificationUrl: "https://auth.openai.com/codex/device",
          expiresInSec: 300,
        }),
      };
      const stApi = await readCodexAccountStatus({ client: apiKeyAccountClient, codexHome: isolatedHome });
      assert.equal(stApi.loggedIn, false);
      assert.equal(stApi.oauthLoggedIn, false);
      assert.equal(stApi.oauth.loggedIn, false);
      assert.equal(stApi.oauth.email, "");
      assert.equal(stApi.api.configured, true);
      assert.equal(stApi.api.providerId, "codex-custom");
      assert.equal(stApi.hasApiKey, true);

      // pollDeviceCodeLogin 同样严格要求 type === "chatgpt"
      const started = await startDeviceCodeLogin({ client: apiKeyAccountClient });
      assert.equal(started.state, DEVICE_LOGIN_STATES.AWAITING_VERIFY);
      const polled = await pollDeviceCodeLogin("dev-strict-1", { client: apiKeyAccountClient });
      assert.equal(polled.state, DEVICE_LOGIN_STATES.AWAITING_VERIFY);

      // 当 OAuth (type === "chatgpt") 与 API Key 并存时，两者字段严格隔离且 /api/login/start 干净返回 alreadyLoggedIn: true
      let browserStartCalled = 0;
      const chatgptClient = {
        isAlive: () => true,
        accountRead: async () => ({ account: { type: "chatgpt", email: "pro@openai.com", planType: "pro" } }),
        accountLoginStart: async () => { browserStartCalled++; return { loginId: "should-not-run", authUrl: "https://example.com" }; },
      };
      const stBoth = await readCodexAccountStatus({ client: chatgptClient, codexHome: isolatedHome });
      assert.equal(stBoth.loggedIn, true);
      assert.equal(stBoth.oauth.loggedIn, true);
      assert.equal(stBoth.oauth.email, "pro@openai.com");
      assert.equal(stBoth.oauth.plan, "pro");
      assert.equal(stBoth.api.configured, true);
      assert.equal(stBoth.api.baseUrl, "https://relay.example.com/v1");

      DEFAULT_CODEX_POOL.shards.set("oauth-logged-in", {
        key: "oauth-logged-in",
        providerKey: "codex-chatgpt",
        isOAuthShard: true,
        state: "READY",
        client: chatgptClient,
      });

      const loginStart = await callRoute("POST", "/api/login/start", {});
      assert.equal(loginStart.status, 200);
      assert.equal(loginStart.body.ok, true);
      assert.equal(loginStart.body.alreadyLoggedIn, true);
      assert.equal(loginStart.body.email, "pro@openai.com");
      assert.equal(browserStartCalled, 0);

      // 速率限制状态透传至 /api/login/status 与 /api/codex/login/status
      noteCodexRateLimits({
        accountId: "acct_1",
        ordinaryUsageAllowed: true,
        rateLimits: {
          planType: "pro",
          primary: { usedPercent: 35, windowDurationMins: 300, resetsAt: 1799999999 },
        },
      });
      const loginStatus = await callRoute("GET", "/api/login/status");
      assert.equal(loginStatus.status, 200);
      assert.equal(loginStatus.body.limits?.rateLimits?.primary?.usedPercent, 35);
      const codexStatus = await callRoute("GET", "/api/codex/login/status");
      assert.equal(codexStatus.status, 200);
      assert.equal(codexStatus.body.limits?.rateLimits?.primary?.remainingPercent, 65);
    } finally {
      DEFAULT_CODEX_POOL.shards.clear();
      clearDeviceCodeLoginFlows();
      bindEnginePorts(null);
    }
  });

  it("logout calls accountLogout, purges all shard auth.json copies, preserves active relay shards, and syncShardAuthBack refuses credential revival", async () => {
    bindEnginePorts(null);
    bindEnginePorts(CODEX_ENGINE_PORTS);
    const codexHome = defaultCodexHome();
    fs.mkdirSync(codexHome, { recursive: true });
    const globalAuth = path.join(codexHome, "auth.json");
    const oauthPayload = JSON.stringify({ last_refresh: "2026-01-01T00:00:00Z", tokens: { access_token: "at_old", refresh_token: "rt_old" } });
    fs.writeFileSync(globalAuth, oauthPayload, { mode: 0o600 });

    // 模拟 OAuth 分片落盘了独立 auth.json 副本
    const shardHome = path.join(CFG.home, ".codnexture", "shards", "deadbeef1122334455667788", "home");
    fs.mkdirSync(shardHome, { recursive: true });
    const shardAuth = path.join(shardHome, "auth.json");
    fs.writeFileSync(shardAuth, oauthPayload, { mode: 0o600 });

    let logoutRpcCalls = 0;
    let oauthClosed = 0;
    let relayClosed = 0;
    const oauthClient = {
      isAlive: () => true,
      accountLoginStart: async () => ({}),
      accountLogout: async () => { logoutRpcCalls++; return {}; },
      close: () => { oauthClosed++; },
    };
    const relayClient = {
      isAlive: () => true,
      close: () => { relayClosed++; },
    };

    DEFAULT_CODEX_POOL.shards.clear();
    DEFAULT_CODEX_POOL.shards.set("oauth-idle", {
      key: "oauth-idle",
      providerKey: "codex-chatgpt",
      authIdentity: "oauth",
      isOAuthShard: true,
      state: "READY",
      activeTurnCount: 0,
      pendingApprovalCount: 0,
      inFlightRpcCount: 0,
      dirs: { codexHome: shardHome },
      client: oauthClient,
      loadedThreads: new Map(),
    });
    DEFAULT_CODEX_POOL.shards.set("relay-busy", {
      key: "relay-busy",
      providerKey: "codex-custom",
      authIdentity: "apikey:codex-custom:abc",
      isOAuthShard: false,
      state: "BUSY",
      activeTurnCount: 1,
      pendingApprovalCount: 0,
      inFlightRpcCount: 0,
      dirs: { codexHome: mkTmp("relay-home-") },
      client: relayClient,
      loadedThreads: new Map(),
    });

    try {
      const res = await callRoute("POST", "/api/codex/login/logout", {});
      assert.equal(res.status, 200);
      assert.equal(res.body.ok, true);
      assert.equal(logoutRpcCalls, 1, "logout must invoke client.accountLogout()");
      assert.equal(fs.existsSync(globalAuth), false, "global auth.json must be deleted");
      assert.equal(fs.existsSync(shardAuth), false, "shard auth.json copy must be purged");
      assert.equal(oauthClosed, 1, "idle OAuth shard must be evicted");
      assert.equal(DEFAULT_CODEX_POOL.shards.has("oauth-idle"), false);

      // 无关的活跃中转站分片绝对不能被登出误杀
      assert.equal(relayClosed, 0, "logout must NOT kill unrelated running relay shard");
      assert.equal(DEFAULT_CODEX_POOL.shards.has("relay-busy"), true);

      // 即使分片目录里仍残留独立 auth.json 副本，全局 auth.json 不存在时 syncShardAuthBack 严禁反向复活
      fs.writeFileSync(shardAuth, oauthPayload, { mode: 0o600 });
      const revivalAttempt = syncShardAuthBack(codexHome, shardHome, true);
      assert.equal(revivalAttempt.synced, false);
      assert.equal(revivalAttempt.purgedStale, true);
      assert.equal(fs.existsSync(globalAuth), false, "deleted global auth.json must NEVER be revived");
      assert.equal(fs.existsSync(shardAuth), false, "stale shard auth.json copy must be destroyed");

      // 反向保护：缺时间戳或更旧的分片副本严禁覆盖全局凭据（fail-closed）
      fs.writeFileSync(globalAuth, oauthPayload, { mode: 0o600 });
      const ambiguousPayload = JSON.stringify({ tokens: { access_token: "at_ambiguous", refresh_token: "rt_ambiguous" } });
      fs.writeFileSync(shardAuth, ambiguousPayload, { mode: 0o600 });
      const rejected = syncShardAuthBack(codexHome, shardHome, true);
      assert.equal(rejected.synced, false);
      assert.equal(rejected.purgedStale, true);
      assert.equal(fs.readFileSync(globalAuth, "utf8"), oauthPayload);
      assert.equal(fs.lstatSync(shardAuth).isSymbolicLink(), true);

      // P0-06 止损：禁用遗留普通 auth.json 副本自动反向覆盖全局凭据，防止并发刷新回退；统一删副本并重建软链
      fs.unlinkSync(shardAuth);
      const refreshedPayload = JSON.stringify({ last_refresh: "2099-01-01T00:00:00Z", tokens: { access_token: "at_fresh", refresh_token: "rt_fresh" } });
      fs.writeFileSync(shardAuth, refreshedPayload, { mode: 0o600 });
      const updated = syncShardAuthBack(codexHome, shardHome, true);
      assert.equal(updated.synced, false);
      assert.equal(updated.purgedStale, true);
      assert.equal(updated.reason, "plain_copy_writeback_disabled");
      assert.equal(fs.readFileSync(globalAuth, "utf8"), oauthPayload, "global auth.json must not be overwritten by plain shard copy");
      assert.equal(fs.lstatSync(shardAuth).isSymbolicLink(), true);
    } finally {
      DEFAULT_CODEX_POOL.shards.clear();
      clearCodexCredentials({ keepApiProviders: false });
      bindEnginePorts(null);
    }
  });

  it("blocks empty-prevBase cross-origin key exfil, clears baseUrl in both stores, guards tunnel allowlist, enforces /models SSRF, and returns 404 for unknown /api/login/*", async () => {
    bindEnginePorts(null);
    bindEnginePorts(CODEX_ENGINE_PORTS);

    let mockHits = 0;
    const mockUpstream = http.createServer((req, res) => {
      mockHits++;
      res.writeHead(200, { "Content-Type": "application/json" });
      res.end(JSON.stringify({ data: [{ id: "m1" }] }));
    });
    await new Promise((r) => mockUpstream.listen(0, "127.0.0.1", r));
    const port = mockUpstream.address().port;

    const tunnel = await createCodexNetTunnel({ allowLoopback: false });
    const tryTunnelConnect = (hostPort) => new Promise((resolve) => {
      const req = http.request({
        host: "127.0.0.1",
        port: tunnel.port,
        method: "CONNECT",
        path: hostPort,
        headers: {
          "Proxy-Authorization": `Basic ${Buffer.from(`codex:${tunnel.token}`).toString("base64")}`,
        },
      });
      req.on("connect", (res, socket) => { socket.destroy(); resolve(res.statusCode); });
      req.on("response", (res) => { res.resume(); resolve(res.statusCode); });
      req.on("error", () => resolve(0));
      req.end();
    });

    try {
      // 0) 未注册的任意 provider ID 必须被拒绝（防止幽灵条目落盘）
      const unregSave = await callRoute("POST", "/api/codex/provider/save", {
        id: "official-empty-base",
        apiKey: "sk-proj-officialkey1234567890",
        baseUrl: "",
      });
      assert.equal(unregSave.status, 400);

      // 1) 空 prevBase（官方 OpenAI 密钥）+ 恶意新 baseUrl 且不传 apiKey -> 必须拒绝防偷 Key
      const saveOfficial = await callRoute("POST", "/api/codex/provider/save", {
        id: "codex-custom",
        apiKey: "sk-proj-officialkey1234567890",
        baseUrl: "",
      });
      assert.equal(saveOfficial.status, 200);
      assert.equal(loadCodexApiCredentials({ providerId: "codex-custom" })?.baseUrl, "");

      const exfilAttempt = await callRoute("POST", "/api/codex/provider/save", {
        id: "codex-custom",
        baseUrl: `http://127.0.0.1:${port}/v1`,
      });
      assert.equal(exfilAttempt.status, 400, "empty prevBase must normalize to https://api.openai.com/v1 and block cross-origin key reuse");

      // 2) 显式 baseUrl: "" 同步清空 ccapp-providers.json 与 api-providers.json
      const saveCustom = await callRoute("POST", "/api/codex/provider/save", {
        id: "codex-custom",
        apiKey: "sk-relay-initial-123456",
        baseUrl: `http://127.0.0.1:${port}/v1`,
        wireApi: "chat_completions",
      });
      assert.equal(saveCustom.status, 200);
      assert.equal(providerById("codex-custom")?.baseUrl, `http://127.0.0.1:${port}/v1`);
      assert.equal(loadCodexApiCredentials({ providerId: "codex-custom" })?.baseUrl, `http://127.0.0.1:${port}/v1`);

      const clearBase = await callRoute("POST", "/api/codex/provider/save", {
        id: "codex-custom",
        apiKey: "sk-new-official-987654",
        baseUrl: "",
      });
      assert.equal(clearBase.status, 200);
      assert.equal(providerById("codex-custom")?.baseUrl, "");
      assert.equal(loadCodexApiCredentials({ providerId: "codex-custom" })?.baseUrl, "");

      // 3) 保存失败或 clearKey: true 绝不污染隧道非 443 白名单
      const failedSave = await callRoute("POST", "/api/codex/provider/save", {
        id: "bad-no-key",
        baseUrl: "https://unapproved.example.com:8443/v1",
      });
      assert.ok(failedSave.status === 400 || failedSave.status === 403, `expected 400 or 403 (offline DNS guard), got ${failedSave.status}`);
      assert.ok(failedSave.body?.error, "failed save must return error body");
      assert.equal(await tryTunnelConnect("unapproved.example.com:8443"), 403, "failed save must not pollute tunnel allowlist");
      const failedLoopbackNoKey = await callRoute("POST", "/api/codex/provider/save", {
        id: "bad-no-key-loopback",
        baseUrl: `http://127.0.0.1:${port}/v1`,
      });
      assert.equal(failedLoopbackNoKey.status, 400, "missing apiKey on valid loopback relay must return 400");

      const clearKeySave = await callRoute("POST", "/api/codex/provider/save", {
        id: "codex-custom",
        clearKey: true,
        baseUrl: "https://cleared.example.com:9443/v1",
      });
      assert.equal(clearKeySave.status, 200);
      assert.equal(await tryTunnelConnect("cleared.example.com:9443"), 403, "clearKey must not allow endpoint in tunnel");

      // 4) /api/codex/provider/models 强制拦截全部私网/非允许回环 SSRF，零出站请求
      mockHits = 0;
      const ssrfCases = [
        { baseUrl: "http://169.254.169.254/v1", expectStatus: 400 },
        { baseUrl: "https://169.254.169.254/v1", expectStatus: 403 },
        { baseUrl: "https://10.0.0.1/v1", expectStatus: 403 },
        { baseUrl: "https://127.0.0.2/v1", expectStatus: 403 },
        { baseUrl: "https://[::ffff:127.0.0.1]/v1", expectStatus: 403 },
        { baseUrl: `http://127.0.0.1:${port}/v1`, expectStatus: 403 }, // 未保存的任意回环端口探测必须拦截
      ];
      for (const tc of ssrfCases) {
        const r = await callRoute("POST", "/api/codex/provider/models", {
          id: "codex-custom",
          baseUrl: tc.baseUrl,
          apiKey: "sk-probe-test",
        });
        assert.equal(r.status, tc.expectStatus, `expected ${tc.expectStatus} for ${tc.baseUrl}, got ${r.status}`);
        assert.equal(r.body?.ok, false);
      }
      assert.equal(mockHits, 0, "SSRF-blocked /models must NEVER send outbound HTTP request");

      // 5) Codex 引擎下未匹配的 /api/login/* 返回 404，绝不穿透到 AGY routeLogin
      const unknown1 = await callRoute("POST", "/api/login/unknown", {});
      assert.equal(unknown1.next, false);
      assert.equal(unknown1.status, 404);
      const unknown2 = await callRoute("POST", "/api/login/code", { code: "1234" });
      assert.equal(unknown2.next, false);
      assert.equal(unknown2.status, 404);
    } finally {
      await tunnel.close();
      await new Promise((r) => mockUpstream.close(r));
      clearCodexCredentials({ keepApiProviders: false });
      bindEnginePorts(null);
    }
  });
});
