// ─────────────────────────────────────────────────────────────────────
//  codex-multi-custom-providers.test.mjs
//  回归覆盖：
//    1. Codnexture 支持添加、命名、更新、切换、持久化、删除多个 OpenAI 兼容接口（codex-custom-*）
//    2. 新建草稿测试/拉取模型绝不泄漏内置 codex-custom 的已保存 Key 或回环白名单
//    3. 动态接口与分片隔离（isOAuthShardInfo / prepareCodexTurnContext / classifyCodexProvider / guessModelsUrls）
//    4. 删除当前生效动态接口时安全回退默认厂商并同步清理 api-providers.json 与设置；强制数量上限
// ─────────────────────────────────────────────────────────────────────
import { describe, it, after } from "node:test";
import assert from "node:assert/strict";
import fs from "node:fs";
import http from "node:http";
import os from "node:os";
import path from "node:path";
import { Readable } from "node:stream";

const tmpRoot = fs.realpathSync(fs.mkdtempSync(path.join(os.tmpdir(), "codex-multi-custom-")));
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
const { MAX_DYNAMIC_CODEX_CUSTOM, isCodexCustomId, isDynamicCodexCustomId } = await import("../gw/engine-catalog.mjs");
const { SETTINGS } = await import("../gw/settings.mjs");
const {
  _reloadProvidersForTest,
  applyProvider,
  fetchProviderModels,
  providerBrief,
  providerById,
  routeProviders,
  upsertProvider,
} = await import("../gw/providers.mjs");
const { isOAuthShardInfo } = await import("../gw/codex-pool-dirs.mjs");
const { prepareCodexTurnContext } = await import("../gw/codex-turn-inputs.mjs");
const { classifyCodexProvider } = await import("../gw/codex-usage-rollout.mjs");
const { guessModelsUrls } = await import("../gw/models.mjs");
const { loadCodexApiCredentials } = await import("../gw/codex-auth.mjs");
const { closeCodexIngress } = await import("../gw/codex-proxy.mjs");

bindEnginePorts(CODEX_ENGINE_PORTS);

function callHandler(handler, method, rawPath, bodyObj = null) {
  return new Promise((resolve, reject) => {
    const u = new URL(rawPath, "http://127.0.0.1");
    const payload = bodyObj == null ? "" : JSON.stringify(bodyObj);
    const req = Readable.from(payload ? [Buffer.from(payload, "utf8")] : []);
    req.method = method;
    req.url = rawPath;
    req.headers = payload
      ? { "content-type": "application/json", "content-length": String(Buffer.byteLength(payload)) }
      : {};
    let status = 200;
    const chunks = [];
    const res = {
      headersSent: false,
      writeHead(code) { status = code; this.headersSent = true; },
      setHeader() {},
      end(data) {
        if (data) chunks.push(Buffer.isBuffer(data) ? data : Buffer.from(String(data)));
        const text = Buffer.concat(chunks).toString("utf8");
        let json = null;
        try { json = text ? JSON.parse(text) : null; } catch {}
        resolve({ status, text, json });
      },
    };
    Promise.resolve(handler(req, res, u, u.pathname)).then((ret) => {
      if (ret === Symbol.for("next") || (!res.headersSent && chunks.length === 0)) {
        resolve({ status: 404, text: "", json: null });
      }
    }).catch(reject);
  });
}

// 本地假上游：两个不同端口的回环兼容接口
const serverA = http.createServer((req, res) => {
  res.writeHead(200, { "content-type": "application/json" });
  res.end(JSON.stringify({
    object: "list",
    data: [{ id: "deepseek-chat", context_length: 128000 }, { id: "deepseek-reasoner", context_length: 128000 }],
  }));
});
const serverB = http.createServer((req, res) => {
  res.writeHead(200, { "content-type": "application/json" });
  res.end(JSON.stringify({
    object: "list",
    data: [{ id: "qwen-max", context_length: 262144 }],
  }));
});
await new Promise((r) => serverA.listen(0, "127.0.0.1", r));
await new Promise((r) => serverB.listen(0, "127.0.0.1", r));
const urlA = `http://127.0.0.1:${serverA.address().port}/v1`;
const urlB = `http://127.0.0.1:${serverB.address().port}/v1`;

after(async () => {
  await closeCodexIngress();
  await new Promise((r) => serverA.close(r));
  await new Promise((r) => serverB.close(r));
  fs.rmSync(tmpRoot, { recursive: true, force: true });
});

describe("Codnexture 多自定义兼容接口", () => {
  let idA = "";
  let idB = "";

  it("支持创建多个独立兼容接口，各自隔离凭据、标签、协议与模型", async () => {
    // 缺地址 / 缺 Key / clearKey 新建一律拒绝
    const noUrl = await callHandler(routeCodex, "POST", "/api/codex/provider/save", {
      create: true, label: "坏的", apiKey: "sk-x", wireApi: "chat_completions",
    });
    assert.equal(noUrl.status, 400);
    const noKey = await callHandler(routeCodex, "POST", "/api/codex/provider/save", {
      create: true, label: "坏的", baseUrl: urlA, wireApi: "chat_completions",
    });
    assert.equal(noKey.status, 400);
    const badClear = await callHandler(routeCodex, "POST", "/api/codex/provider/save", {
      create: true, clearKey: true,
    });
    assert.equal(badClear.status, 400);

    // 创建接口 A（DeepSeek）
    const resA = await callHandler(routeCodex, "POST", "/api/codex/provider/save", {
      create: true,
      label: "DeepSeek",
      baseUrl: urlA,
      apiKey: "sk-ds-1111aaaa",
      wireApi: "chat_completions",
      defaultModel: "deepseek-chat",
      extraModels: [{ id: "deepseek-reasoner", contextWindow: 128000 }],
    });
    assert.equal(resA.status, 200, resA.text);
    assert.equal(resA.json.ok, true);
    assert.ok(isDynamicCodexCustomId(resA.json.id), `应分配 codex-custom-* ID，实际=${resA.json.id}`);
    assert.equal(resA.json.label, "DeepSeek");
    idA = resA.json.id;

    // 创建接口 B（通义千问）
    const resB = await callHandler(routeCodex, "POST", "/api/codex/provider/save", {
      create: true,
      label: "通义千问",
      baseUrl: urlB,
      apiKey: "sk-qwen-2222bbbb",
      wireApi: "responses",
      defaultModel: "qwen-max",
    });
    assert.equal(resB.status, 200, resB.text);
    assert.ok(isDynamicCodexCustomId(resB.json.id));
    assert.notEqual(resB.json.id, idA);
    idB = resB.json.id;

    // GET /api/providers 与 providerBrief 均完整列出两家，且标记可用
    const listRes = await callHandler(routeProviders, "GET", "/api/providers");
    assert.equal(listRes.status, 200);
    const provA = listRes.json.providers.find((p) => p.id === idA);
    const provB = listRes.json.providers.find((p) => p.id === idB);
    assert.ok(provA && provB, "两家自定义兼容接口都应出现在列表里");
    assert.equal(provA.label, "DeepSeek");
    assert.equal(provA.wireApi, "chat_completions");
    assert.equal(provA.hasKey, true);
    assert.equal(provA.keyTail, "aaaa");
    assert.equal(provB.label, "通义千问");
    assert.equal(provB.wireApi, "responses");
    assert.equal(provB.keyTail, "bbbb");

    const brief = providerBrief();
    assert.equal(brief.find((x) => x.id === idA)?.usable, true);
    assert.equal(brief.find((x) => x.id === idB)?.usable, true);

    // api-providers.json 独立落盘
    assert.equal(loadCodexApiCredentials({ providerId: idA })?.apiKey, "sk-ds-1111aaaa");
    assert.equal(loadCodexApiCredentials({ providerId: idB })?.apiKey, "sk-qwen-2222bbbb");
  });

  it("重读磁盘配置不丢失、可仅改名不重填 Key、跨源改地址必须重填 Key", async () => {
    _reloadProvidersForTest();
    assert.equal(providerById(idA)?.label, "DeepSeek");
    assert.equal(providerById(idB)?.label, "通义千问");

    // 仅改名称（不传 apiKey）
    const renamed = await callHandler(routeCodex, "POST", "/api/codex/provider/save", {
      id: idA,
      label: "DeepSeek 生产",
      baseUrl: urlA,
      wireApi: "chat_completions",
    });
    assert.equal(renamed.status, 200, renamed.text);
    assert.equal(renamed.json.label, "DeepSeek 生产");
    assert.equal(providerById(idA)?.label, "DeepSeek 生产");
    assert.equal(providerById(idA)?.apiKey, "sk-ds-1111aaaa");

    // 更换不同 origin 地址且不填新 Key -> 拒绝防 Key 外泄
    const crossOrigin = await callHandler(routeCodex, "POST", "/api/codex/provider/save", {
      id: idA,
      baseUrl: urlB,
      wireApi: "chat_completions",
    });
    assert.equal(crossOrigin.status, 400);
    assert.equal(providerById(idA)?.baseUrl, urlA);
  });

  it("新建草稿探测/拉取模型绝不回落内置 codex-custom 的已存 Key 或回环白名单", async () => {
    // 先给内置 codex-custom 存上回环地址和 Key
    const saveBuiltin = await callHandler(routeCodex, "POST", "/api/codex/provider/save", {
      id: "codex-custom",
      baseUrl: urlA,
      apiKey: "sk-builtin-secret-9999",
      wireApi: "chat_completions",
    });
    assert.equal(saveBuiltin.status, 200);

    // 关闭 CCAPP_TEST 临时验证生产回环校验：草稿绝不能借用内置 codex-custom 的已存回环地址
    const prevTestFlag = process.env.CCAPP_TEST;
    delete process.env.CCAPP_TEST;
    try {
      const draftTest = await callHandler(routeCodex, "POST", "/api/codex/provider/test", {
        id: "",
        draft: true,
        baseUrl: urlA,
        wireApi: "chat_completions",
      });
      assert.equal(draftTest.status, 403, "未保存草稿测回环必须拦截，不能借用内置 codex-custom 的回环白名单");
      assert.equal(draftTest.json.error, "ssrf_blocked");
    } finally {
      if (prevTestFlag !== undefined) process.env.CCAPP_TEST = prevTestFlag;
    }

    // 草稿拉模型不填 Key 必须报缺 Key，绝不偷用内置 codex-custom 的 Key
    const draftFetch = await fetchProviderModels({ id: "", draft: true, baseUrl: urlA, apiKey: "" });
    assert.equal(draftFetch.ok, false);
    assert.match(draftFetch.message, /密钥|Key/i);
  });

  it("动态兼容接口在分片隔离、计量分类、模型清单猜址与回合上下文中行为一致", async () => {
    assert.equal(isCodexCustomId(idA), true);
    assert.equal(isOAuthShardInfo({ providerKey: idA, authIdentity: "default" }), false);
    assert.equal(classifyCodexProvider(idA), "codex-custom");

    const urls = guessModelsUrls(urlA, providerById(idA));
    assert.ok(urls.some((u) => u.endsWith("/models")), "应按 OpenAI/Bearer 规则猜 /models");
    assert.ok(!urls.some((u) => u.includes("v1beta")), "不得误走 Gemini v1beta");

    // 两个动态接口的回合上下文生成独立 effAuthIdentity 与本地代理端口
    const ctxA = await prepareCodexTurnContext({
      cwd: testWorkspace,
      effectiveTrusted: true,
      model: "deepseek-chat",
      providerId: idA,
    });
    const ctxB = await prepareCodexTurnContext({
      cwd: testWorkspace,
      effectiveTrusted: true,
      model: "qwen-max",
      providerId: idB,
    });
    assert.equal(ctxA.ok, true, ctxA.error);
    assert.equal(ctxB.ok, true, ctxB.error);
    assert.ok(ctxA.effAuthIdentity.startsWith(`apikey:${idA}:`));
    assert.ok(ctxB.effAuthIdentity.startsWith(`apikey:${idB}:`));
    assert.notEqual(ctxA.effAuthIdentity, ctxB.effAuthIdentity);
    assert.notEqual(ctxA.effProviderConfig.baseUrl, ctxB.effProviderConfig.baseUrl);
  });

  it("删除当前生效的动态接口时清理凭据并安全回退，且强制上限", async () => {
    SETTINGS.provider = idA;
    SETTINGS.model = "deepseek-chat";
    applyProvider();
    assert.equal(providerById(idA)?.id, idA);

    const delA = await callHandler(routeProviders, "POST", "/api/providers/delete", { id: idA });
    assert.equal(delA.status, 200, delA.text);
    assert.equal(delA.json.deleted, true);
    assert.equal(delA.json.provider, null);
    assert.equal(providerById(idA), null);
    assert.equal(loadCodexApiCredentials({ providerId: idA }), null);
    assert.equal(SETTINGS.provider, null, "删除正在用的接口后设置应回退");
    assert.ok(providerById(idB), "未删除的接口 B 保持完好");

    // 上限检查：最多 MAX_DYNAMIC_CODEX_CUSTOM 个动态接口
    const created = [];
    const curList = await callHandler(routeProviders, "GET", "/api/providers");
    const existingCount = curList.json.providers.filter((p) => isDynamicCodexCustomId(p.id)).length;
    assert.equal(existingCount, 1, "此时应仅剩 idB 一个动态接口");
    for (let i = existingCount; i < MAX_DYNAMIC_CODEX_CUSTOM; i++) {
      const r = upsertProvider("", {
        create: true,
        label: `EP-${i}`,
        baseUrl: urlA,
        apiKey: `sk-cap-${i}`,
        wireApi: "chat_completions",
      }, { skipCodexCleanup: true });
      assert.equal(r.ok, true, `第 ${i + 1} 个应成功：${JSON.stringify(r)}`);
      created.push(r.id);
    }
    const over = upsertProvider("", {
      create: true,
      label: "OverCap",
      baseUrl: urlA,
      apiKey: "sk-over",
      wireApi: "chat_completions",
    }, { skipCodexCleanup: true });
    assert.equal(over.error, "too_many_providers");
    assert.equal(over.status, 400);

    // 清理测试中批量创建的条目
    for (const cid of created) {
      await callHandler(routeProviders, "POST", "/api/providers/delete", { id: cid });
    }
  });
});
