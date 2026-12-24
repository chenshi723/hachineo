// Providers domain regression suite (R-151 template for domain-named gateway tests).
//
// Migrated legacy wave suites (zero assertion loss; old wave files removed from gw-lint-baseline.json):
//   - a0610-main-provtypes.test.mjs  (2 tests: malformed provider field fallback + usdCny backoff/dedup)
//   - fix-c-stray-key.test.mjs       (4 tests: login-provider stray key ignore/clear/live-models/no-legacy-key)
//   - v0516.test.mjs                 (6 tests: withConfigured/contextWindow/compactLineOf/routeProviders save)
// Plus 2 shared-fixture contract checks verifying `fixtures/http-mock.mjs` and `fixtures/mock-acp.mjs` reuse.
//
// Subsequent domains (`sched`, `queue`, `acp`) follow this same top-level `<domain>-<aspect>.test.mjs`
// template using `fixtures/{tmp-env,http-mock,mock-acp}.mjs`, and follow "迁完再收旧钩子" (only tighten
// `_billForTest` / `_schedForTest` / `_extForTest` once every domain consumer test has migrated).
import "../gw/config.mjs";
import { test } from "node:test";
import assert from "node:assert/strict";
import path from "node:path";
import { CFG } from "../gw/config.mjs";
import {
  acpAuthType,
  isProviderUsable,
  keyOf,
  providerById,
  routeProviders,
  testProvider,
  upsertProvider,
  usdCny,
} from "../gw/providers.mjs";
import { normalizeFetchBase } from "../gw/providers-sync.mjs";
import { bindEnginePorts } from "../gw/engine-port.mjs";
import { CODEX_ENGINE_PORTS } from "../gw/engine-codex-adapter.mjs";
import {
  cachedModels,
  compactLineOf,
  isLoginMode,
  withConfigured,
} from "../gw/models.mjs";
import { currentModelInfo } from "../gw/claude.mjs";
import { createAcpClient } from "../gw/acp-client.mjs";
import { createMockAcp, runGwScenario, snapshotFile } from "./fixtures/tmp-env.mjs";
import { makeMockReqRes, serveRoutes, startHttpStub } from "./fixtures/http-mock.mjs";

const provFile = path.join(CFG.home, "ccapp-providers.json");

// ── 1. Migrated from a0610-main-provtypes.test.mjs (2 tests) ──

test("内置条目：型号不是字符串 → 用目录里的；自定义条目：非字符串回退预设默认，别的字段照常", () => {
  const r = runGwScenario(
    {
      "ccapp-providers.json": {
        active: "gemini-key",
        providers: {
          "gemini-key": { apiKey: "fixture", defaultModel: 5, fastModel: ["x"] },
          "gemini-custom": {
            baseUrl: "https://example.invalid",
            apiKey: "fixture",
            defaultModel: { id: "m" },
            fastModel: "ok-model",
          },
        },
      },
    },
    `
    const { providerById } = await import(GW + "/providers.mjs");
    const d = providerById("gemini-key");
    const c = providerById("gemini-custom");
    console.log(JSON.stringify({
      dDefaultType: typeof d.defaultModel,
      dFastType: typeof d.fastModel,
      cDefault: c.defaultModel,
      cFast: c.fastModel,
      cBaseUrl: c.baseUrl,
    }));`,
  );
  assert.equal(r.rc, 0, r.stderr);
  assert.deepEqual(r.json, {
    dDefaultType: "string",
    dFastType: "string",
    cDefault: "gemini-3.8-flash",
    cFast: "ok-model",
    cBaseUrl: "https://example.invalid",
  });
});

test("195-E.11：汇率取不到 → 一分钟内不再去等；同时几个请求只发一次", async () => {
  let n = 0;
  const prev = globalThis.fetch;
  globalThis.fetch = async () => {
    n++;
    await new Promise((r) => setTimeout(r, 50));
    throw new Error("offline");
  };
  try {
    await Promise.all([usdCny(), usdCny(), usdCny()]);
    assert.equal(n, 1, "并发合并成一次");
    await usdCny();
    assert.equal(n, 1, "退避期内不再试");
  } finally {
    globalThis.fetch = prev;
  }
});

// ── 2. Migrated from fix-c-stray-key.test.mjs (4 tests) ──

test("C13：登录类厂商上有杂 key 时仍算登录态（字面量对象，不写配置）", () => {
  const p = { login: true, apiKey: "sk-test-fixture-stray-key" };
  assert.equal(keyOf(p), null, "login 厂商上的杂 key 必须被 keyOf 忽略");
  assert.equal(isLoginMode(p), true, "login 厂商的杂 key 不得关掉登录态");
  const p2 = { id: "antigravity", login: true, apiKey: "sk-test-fixture-stray-key" };
  assert.equal(isLoginMode(p2), true);
});

test("C13：登录类厂商不再接受新 key，且空 key 保存不报 need_key", () => {
  const snap = snapshotFile(provFile);
  try {
    const r = upsertProvider("antigravity", { apiKey: "sk-test-fixture-new-stray" });
    assert.equal(r.ok, true, JSON.stringify(r));
    assert.equal(r.keyIgnored, true, "应告知界面密钥没存");
    assert.equal(providerById("antigravity").apiKey, undefined, "新 key 不得存进登录类厂商");
    const r2 = upsertProvider("antigravity", { apiKey: "" });
    assert.equal(r2.ok, true, "登录类厂商本来就不用 key，空 key 保存不得报 need_key：" + JSON.stringify(r2));
  } finally {
    snap.restore();
  }
});

test("C13：已存杂 key 的完整链路（子进程自有 home）——登录态 + 保存自愈 + live 清单", () => {
  const mockAgy = "#!/bin/sh\nprintf 'gemini-9-testmodel-high\\tGemini 9 Testmodel (High)\\n'\n";
  const r = runGwScenario(
    {
      "ccapp-providers.json": { active: "antigravity", providers: { antigravity: { apiKey: "sk-test-fixture-stray-key" } } },
      "agy": { content: mockAgy, mode: 0o755 },
    },
    `
    const path = (await import("node:path")).default;
    const CFG = await import(GW + "/config.mjs");
    CFG.PATHS.agy = path.join(HOME_DIR, "agy");
    const P = await import(GW + "/providers.mjs");
    const M = await import(GW + "/models.mjs");
    const before = M.isLoginMode(P.providerById("antigravity"));
    const saved = P.upsertProvider("antigravity", { defaultModel: "gemini-3.8-flash" });
    const afterKey = P.providerById("antigravity").apiKey ?? null;
    const list = await M.fetchModels(true, P.providerById("antigravity"));
    console.log(JSON.stringify({ before, cleared: !!saved.keyCleared, afterKey, live: list.some((m) => m.id === "gemini-9-testmodel") }));`,
  );
  assert.equal(r.rc, 0, r.stderr);
  assert.deepEqual(
    r.json,
    { before: true, cleared: true, afterKey: null, live: true },
    "杂 key 在时登录态要是 true；保存要清掉它；live 清单要回来：" + r.out,
  );
});

test("login 厂商无显式条目时不得继承遗留 ANTHROPIC_API_KEY / ccapp-config，且 termKeyFile 不落盘", () => {
  const r = runGwScenario(
    {
      "ccapp-config.json": { apiKey: "sk-legacy-deepseek-from-config" },
      "ccapp-providers.json": { active: "deepseek", providers: { deepseek: { apiKey: "sk-ds" } } },
    },
    `
    process.env.ANTHROPIC_API_KEY = "sk-legacy-env-anthropic";
    const P = await import(GW + "/providers.mjs");
    const C = await import(GW + "/claude.mjs");
    const tk = C.termKeyFile(P.PROVIDER);
    const tkStray = C.termKeyFile({ id: "antigravity", login: true, apiKey: "sk-stray-key" });
    console.log(JSON.stringify({ id: P.PROVIDER.id, key: P.keyOf(P.PROVIDER), apiKey: P.API_KEY, tk, tkStray }));`,
  );
  assert.equal(r.rc, 0, r.stderr);
  assert.deepEqual(
    r.json,
    { id: "antigravity", key: null, apiKey: null, tk: "", tkStray: "" },
    "antigravity 不得回落读取遗留 key，termKeyFile 不得写盘：" + r.out,
  );
});

// ── 3. Migrated from v0516.test.mjs (6 tests) ──

const P = (o) => ({
  id: "custom-prov-domain",
  custom: true,
  baseUrl: "http://127.0.0.1:1",
  apiKey: "fixture-only",
  defaultModel: "m-big",
  fastModel: "m-big",
  ...o,
});

test("清单为空：列出配置的默认/快速模型，可选（#66 第 5 项）", () => {
  assert.deepEqual(withConfigured([], P()).map((m) => [m.id, m.context_window, m.configured]), [["m-big", 0, true]]);
  assert.deepEqual(withConfigured([], P({ fastModel: "m-fast" })).map((m) => m.id), ["m-big", "m-fast"]);
  // 原生/登录/预置不动
  assert.deepEqual(withConfigured([], P({ custom: false })), []);
});

test("声明的窗口：补齐所有上游窗口为 0 的模型、extraModels 优先且不覆盖上游报的（#67 / fix4）", () => {
  const p = P({ contextWindow: 1048576, extraModels: [{ id: "other", contextWindow: 200000 }] });
  assert.equal(withConfigured([], p)[0].context_window, 1048576);
  const list = withConfigured(
    [{ id: "m-big", context_window: 0 }, { id: "other", context_window: 0 }, { id: "third", context_window: 0 }, { id: "m-big2", context_window: 64000 }],
    p,
  );
  assert.deepEqual(list.map((m) => m.context_window), [1048576, 200000, 1048576, 64000]);
  assert.equal(withConfigured([{ id: "m-big", context_window: 128000 }], p)[0].context_window, 128000);
});

test("桥那种接口：声明了窗口就进缓存与 currentModelInfo（#67）", () => {
  const p = P({ id: "custom-prov-domain-b", contextWindow: 1048576 });
  assert.equal(cachedModels(p).length, 1);
  assert.equal(currentModelInfo("m-big", p).context_window, 1048576);
  const q = P({ id: "custom-prov-domain-c" });
  assert.equal(currentModelInfo("m-big", q).context_window, 0);
});

test("压缩线 = min(设置, 窗口)；第三方不知道窗口按 200k（#67）", () => {
  assert.equal(compactLineOf(528000, 0, P()), 200000);
  assert.equal(compactLineOf(528000, 1048576, P()), 528000);
  assert.equal(compactLineOf(100000, 0, P()), 100000);
  assert.equal(compactLineOf(528000, 0, { nativeModels: true }), 528000);
  assert.equal(compactLineOf(null, 200000, P()), null);
});

test("接口设置：上下文窗口存得上、0 清空、乱填报错不悄悄丢（#67）", async () => {
  const snap = snapshotFile(provFile);
  const app = await serveRoutes(routeProviders);
  try {
    const { json: r } = await app.postJson("/api/providers/save", {
      id: "gemini-custom",
      baseUrl: "https://api.example.com",
      apiKey: "fixture-only",
      defaultModel: "m",
      contextWindow: 1048576,
    });
    assert.equal(r.provider.contextWindow, 1048576);
    for (const bad of [1024.5, 100, 99999999, "abc", false, true, [], [131072], "   ", {}]) {
      const { status, json: e } = await app.postJson("/api/providers/save", { id: r.id, contextWindow: bad });
      assert.equal(status, 400, `bad contextWindow ${JSON.stringify(bad)} must return 400`);
      assert.equal(e.error, "bad_context_window", JSON.stringify(bad));
      assert.equal(providerById(r.id)?.contextWindow, 1048576, `invalid contextWindow ${JSON.stringify(bad)} must NOT clear existing value`);
    }
    const { json: r2 } = await app.postJson("/api/providers/save", { id: r.id, contextWindow: 0 });
    assert.equal(r2.provider.contextWindow, 0);
    // "0" / "" / null 均可合法清空
    for (const clr of ["0", "", null]) {
      const setRes = await app.postJson("/api/providers/save", { id: r.id, contextWindow: 131072 });
      assert.equal(setRes.json.provider.contextWindow, 131072);
      const clrRes = await app.postJson("/api/providers/save", { id: r.id, contextWindow: clr });
      assert.equal(clrRes.status, 200);
      assert.equal(clrRes.json.provider.contextWindow, 0);
    }
    await app.postJson("/api/providers/save", {
      id: "gemini-custom",
      baseUrl: "https://generativelanguage.googleapis.com",
      defaultModel: "gemini-3.8-flash",
      clearKey: true,
    });
  } finally {
    snap.restore();
  }
});

test("手改配置塞的怪窗口不认", () => {
  for (const v of [99999999, 12.5, -1, "1m"]) {
    assert.equal(withConfigured([], P({ contextWindow: v }))[0].context_window, 0, String(v));
  }
});

// ── 4. Shared fixture contract checks (http-mock + mock-acp reuse) ──

test("http-mock 夹具：startHttpStub 支撑 testProvider 试连，makeMockReqRes 支持无套接字直调 routeProviders", async () => {
  const snap = snapshotFile(provFile);
  const stub = await startHttpStub({
    "/v1beta/models": [200, { models: [{ name: "models/gemini-3.8-flash" }] }],
  });
  try {
    const saved = upsertProvider("gemini-custom", {
      baseUrl: stub.baseUrl,
      modelsUrl: `${stub.baseUrl}/v1beta/models`,
      apiKey: "fixture-http-mock-key",
      defaultModel: "gemini-3.8-flash",
    });
    assert.equal(saved.ok, true, JSON.stringify(saved));
    const probe = await testProvider("gemini-custom");
    assert.equal(probe.ok, true, JSON.stringify(probe));
    assert.equal(stub.seen.length, 1);
    assert.equal(stub.seen[0].headers["x-goog-api-key"], "fixture-http-mock-key");

    const { req, res, parsedUrl } = makeMockReqRes({ method: "GET", url: "/api/providers" });
    await routeProviders(req, res, parsedUrl, parsedUrl.pathname);
    assert.equal(res.statusCode, 200);
    const body = res.json();
    assert.ok(Array.isArray(body.providers));
    assert.equal(body.providers.find((x) => x.id === "gemini-custom")?.hasKey, true);
  } finally {
    upsertProvider("gemini-custom", {
      baseUrl: "https://generativelanguage.googleapis.com",
      modelsUrl: "",
      defaultModel: "gemini-3.8-flash",
      clearKey: true,
    });
    snap.restore();
  }
});

test("mock-acp 复用：通过 tmp-env.createMockAcp 与 providers.acpAuthType 完成初始化与认证握手", async () => {
  const authType = acpAuthType(providerById("gemini-key"));
  assert.equal(authType, "gemini-api-key");
  const mock = createMockAcp({
    sessionId: "sess-prov-fixture-1",
    authMethods: [{ id: authType }],
  });
  const client = createAcpClient({
    bin: mock.bin,
    args: mock.args,
    cwd: mock.dir,
    env: process.env,
  });
  try {
    const init = await client.request("initialize", { protocolVersion: 1 }, 5000);
    assert.equal(init.agentInfo?.name, "mock-acp");
    assert.deepEqual(init.authMethods, [{ id: "gemini-api-key" }]);
    const auth = await client.request("authenticate", { methodId: authType, _meta: { "api-key": "fixture-key" } }, 5000);
    assert.equal(auth.ok, true);
    assert.deepEqual(mock.authCalls(), [{ methodId: "gemini-api-key", _meta: { "api-key": "fixture-key" } }]);
  } finally {
    client.close();
    mock.cleanup();
  }
});

test("Audit2 P1-1 & P1-6: codex-relay 复用 openai 规范化规则且 isProviderUsable 校验非空 baseUrl", () => {
  bindEnginePorts(null);
  bindEnginePorts(CODEX_ENGINE_PORTS);
  try {
    assert.equal(
      normalizeFetchBase("https://relay.example.com/v1/", "codex-relay"),
      normalizeFetchBase("https://relay.example.com/v1/", "openai"),
    );
  } finally {
    bindEnginePorts(null);
  }
  assert.equal(
    isProviderUsable({ id: "codex-custom", protocol: "codex-relay", apiKey: "sk-test", baseUrl: "" }),
    false,
    "codex-relay without baseUrl must not be usable",
  );
  assert.equal(
    isProviderUsable({ id: "codex-custom", protocol: "codex-relay", apiKey: "sk-test", baseUrl: "   " }),
    false,
  );
  assert.equal(
    isProviderUsable({ id: "codex-custom", protocol: "codex-relay", apiKey: "", baseUrl: "https://relay.example/v1" }),
    false,
    "codex-relay without apiKey must not be usable",
  );
  assert.equal(
    isProviderUsable({ id: "codex-custom", protocol: "codex-relay", apiKey: "sk-test", baseUrl: "https://relay.example/v1" }),
    true,
    "codex-relay with apiKey and baseUrl must be usable",
  );
});
