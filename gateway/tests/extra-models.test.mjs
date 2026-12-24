// 自定义接口另加型号（11-07 群友：第三方端口加好之后只有默认那一个型号，想再加几个）
import "../gw/config.mjs";   // 放最前：没走 scripts/test.mjs（没有临时 home）就在这里拦下
import fs from "node:fs";
import path from "node:path";
import { test, after } from "node:test";
import assert from "node:assert/strict";
import { CFG } from "../gw/config.mjs";
import { _setSealed, sealed } from "../gw/edition.mjs";
import { withConfigured, extraModelsOf, cachedModels, fetchModels, dropModelCache, normalizeModels } from "../gw/models.mjs";
import { _reloadProvidersForTest, upsertProvider, providerById, applyProvider, openAiConfiguredModels, isOpenAiConfiguredModel, resolveOpenAiModel } from "../gw/providers.mjs";
import { currentModelInfo } from "../gw/claude.mjs";
import { bindAgyEnginePorts } from "../gw/engine-agy-adapter.mjs";
bindAgyEnginePorts();

const provFile = path.join(CFG.home, "ccapp-providers.json");
const provBefore = fs.existsSync(provFile) ? fs.readFileSync(provFile, "utf8") : null;
after(() => {
  try { if (provBefore === null) fs.rmSync(provFile, { force: true }); else fs.writeFileSync(provFile, provBefore); } catch {}
  try { applyProvider(); dropModelCache(); } catch {}
});

const P = (o) => ({ id: "custom-xm", custom: true, baseUrl: "http://127.0.0.1:1", apiKey: "fixture-only", defaultModel: "m-a", ...o });

test("另加的型号接在后面；同名不重复；没写窗口的按这家声明的窗口", () => {
  const p = P({ contextWindow: 1048576, extraModels: [{ id: "m-b", contextWindow: 256000 }, { id: "m-c" }, { id: "m-a" }, { id: "m-b" }] });
  assert.deepEqual(withConfigured([], p).map((m) => [m.id, m.context_window]), [["m-a", 1048576], ["m-b", 256000], ["m-c", 1048576]]);
  // 上游清单拉到了：清单里没有的才补；上游窗口为 0 时优先套 extraModels 窗口，否则回落接口 contextWindow，非 0 窗口不被覆盖
  const merged = withConfigured(
    [{ id: "up-1", context_window: 0 }, { id: "m-b", context_window: 0 }, { id: "m-c", context_window: 64000 }],
    p,
  );
  assert.deepEqual(merged.map((m) => [m.id, m.context_window]), [["up-1", 1048576], ["m-b", 256000], ["m-c", 64000], ["m-a", 1048576]]);
  // 预置厂商、端侧不吃这个字段
  assert.deepEqual(withConfigured([{ id: "x" }], { ...p, custom: false }).map((m) => m.id), ["x"]);
});

test("配置能分享导入、也能手改：形状不对的丢掉，最多 64 个", () => {
  const bad = [{ id: "ok-1" }, { id: "带空格 不行" }, { id: "" }, { id: 3 }, null, { id: "x".repeat(129) }, { id: "ok-2", contextWindow: 99 }];
  assert.deepEqual(extraModelsOf({ extraModels: bad }), [{ id: "ok-1", contextWindow: 0 }, { id: "ok-2", contextWindow: 0 }]);
  assert.equal(extraModelsOf({ extraModels: Array.from({ length: 80 }, (_, i) => ({ id: "m" + i })) }).length, 64);
  assert.deepEqual(extraModelsOf({ extraModels: "m-a" }), []);
});

test("型号名可以是中文、带方括号；空格 / 逗号 / 控制字符仍拒收", () => {
  const id = "中转的中转:[特价C]claude-fable-5";
  assert.deepEqual(extraModelsOf({ extraModels: [{ id }] }), [{ id, contextWindow: 0 }]);
  assert.deepEqual(extraModelsOf({ extraModels: [{ id: "带逗号,不行" }] }), []);
  assert.deepEqual(extraModelsOf({ extraModels: [{ id: "带\n换行" }] }), []);
  const r = upsertProvider("gemini-custom", { baseUrl: "http://127.0.0.1:1", defaultModel: id, fastModel: id, extraModels: [{ id }] });
  assert.ok(r.ok, JSON.stringify(r));
  assert.equal(r.provider.extraModels[0].id, id);
});

test("接口卡保存：存进配置、清单里出现、选它时下发它的窗口；空数组清掉；坏名字拒收", async () => {
  const r = upsertProvider("gemini-custom", { baseUrl: "http://127.0.0.1:1", defaultModel: "m-a", fastModel: "m-a", contextWindow: 1048576,
    extraModels: [{ id: "m-b", contextWindow: 256000 }, { id: "m-c", contextWindow: 0 }] });
  assert.ok(r.ok, JSON.stringify(r));
  assert.deepEqual(r.provider.extraModels, [{ id: "m-b", contextWindow: 256000 }, { id: "m-c", contextWindow: 0 }]);
  const p = providerById(r.id);
  const fetched = (await fetchModels(true, p)).map((m) => m.id);
  for (const id of ["m-a", "m-b", "m-c"]) assert.ok(fetched.includes(id), `应含 ${id}: ${fetched}`);
  const cached = cachedModels(p).map((m) => m.id);
  for (const id of ["m-a", "m-b", "m-c"]) assert.ok(cached.includes(id), `缓存应含 ${id}: ${cached}`);
  assert.equal(currentModelInfo("m-b", p).context_window, 256000);
  assert.equal(upsertProvider(r.id, { extraModels: [{ id: "a b" }] }).error, "bad_extra_models");
  assert.equal(upsertProvider(r.id, { extraModels: [{ id: "m-d", contextWindow: 5 }] }).error, "bad_context_window");
  assert.ok(upsertProvider(r.id, { extraModels: [] }).ok);
  assert.equal(providerById(r.id).extraModels, undefined);
  const after = (await fetchModels(true, providerById(r.id))).map((m) => m.id);
  assert.ok(after.includes("m-a"));
  assert.ok(!after.includes("m-b") && !after.includes("m-c"), "清空后 m-b/m-c 不再出现在清单: " + after);
});

test("OpenAI 兼容接口多模型：发行版禁用；开发版保存/清单/窗口/辅助函数校验与清空", async () => {
  assert.equal(upsertProvider("openai", { baseUrl: "http://127.0.0.1:1/v1", apiKey: "sk-oai-extra-123456", defaultModel: "gpt-4o" }).error, "unknown_provider");
  const prevSealed = sealed();
  _setSealed(false);
  _reloadProvidersForTest();
  try {
    const r = upsertProvider("openai", {
      baseUrl: "http://127.0.0.1:1/v1",
      apiKey: "sk-oai-extra-123456",
      defaultModel: "gpt-4o",
      fastModel: "gpt-4o-mini",
      contextWindow: 128000,
      extraModels: [{ id: "o3-mini", contextWindow: 200000 }, { id: "openai/gpt-4.1", contextWindow: 0 }],
    });
    assert.ok(r.ok, JSON.stringify(r));
    const p = providerById("openai");
    assert.deepEqual(openAiConfiguredModels(p), ["gpt-4o", "gpt-4o-mini", "o3-mini", "openai/gpt-4.1"]);
    assert.equal(isOpenAiConfiguredModel(p, "o3-mini"), true);
    assert.equal(isOpenAiConfiguredModel(p, "claude-opus-5-5"), false);
    assert.equal(resolveOpenAiModel(p, "o3-mini"), "o3-mini");
    assert.equal(resolveOpenAiModel(p, "claude-opus-5-5"), "gpt-4o");
    assert.equal(resolveOpenAiModel(p, ""), "gpt-4o");

    const fetched = await fetchModels(true, p);
    assert.deepEqual(fetched.map((m) => [m.id, m.context_window]), [
      ["gpt-4o", 128000],
      ["gpt-4o-mini", 128000],
      ["o3-mini", 200000],
      ["openai/gpt-4.1", 128000],
    ]);
    assert.equal(currentModelInfo("o3-mini", p).context_window, 200000);
    assert.equal(currentModelInfo("openai/gpt-4.1", p).context_window, 128000);

    assert.equal(upsertProvider("openai", { extraModels: [{ id: "bad://model" }] }).error, "bad_extra_models");
    assert.ok(upsertProvider("openai", { extraModels: [] }).ok);
    assert.deepEqual(openAiConfiguredModels(providerById("openai")), ["gpt-4o", "gpt-4o-mini"]);
    upsertProvider("openai", { clearKey: true });
  } finally {
    _setSealed(prevSealed);
    _reloadProvidersForTest();
  }
});

test("normalizeModels 解析 context_length / max_model_len / input_token_limit 并跳过非法布尔/对象值", () => {
  const list = normalizeModels({
    data: [
      { id: "m-ctx-len", context_length: 131072, max_tokens: 8192 },
      { id: "m-vllm", max_model_len: 65536, output_token_limit: 4096 },
      { id: "m-input-lim", input_token_limit: 262144 },
      { id: "m-bool-skip", context_window: true, context_length: 98304 },
      { id: "m-priority", context_window: 200000, context_length: 131072, max_model_len: 65536 },
    ],
  });
  assert.deepEqual(
    list.map((m) => [m.id, m.context_window, m.max_output_tokens]),
    [
      ["m-ctx-len", 131072, 8192],
      ["m-vllm", 65536, 4096],
      ["m-input-lim", 262144, 0],
      ["m-bool-skip", 98304, 0],
      ["m-priority", 200000, 0],
    ],
  );
});

test("withConfigured 严格优先级与 configured 标记：extraModels > 上游真实窗口 > p.contextWindow > 静态 fallback，绝不泄漏 _fallbackWin 或误标上游模型", () => {
  const p = P({
    defaultModel: "m-default",
    fastModel: "m-fast",
    contextWindow: 131072,
    extraModels: [
      { id: "m-extra-win", contextWindow: 65536 },
      { id: "m-extra-inherit", contextWindow: 0 },
    ],
  });
  const merged = withConfigured(
    [
      { id: "m-extra-win", context_window: 96000 }, // extraModels 显式窗口压过上游真实窗口
      { id: "m-upstream-real", context_window: 96000 }, // 上游真实窗口压过接口默认，且不置 configured: true
      { id: "m-upstream-zero", context_window: 0 }, // 仅借用接口级 p.contextWindow，不得误标 configured: true
      { id: "m-fallback-only", context_window: 272000, _fallbackWin: true }, // 接口级 p.contextWindow 压过静态 fallback，且剥离 _fallbackWin
      { id: "m-default", context_window: 272000, _fallbackWin: true }, // defaultModel 标 configured: true 且接口窗口压过静态 fallback
      { id: "m-extra-inherit", context_window: 272000, _fallbackWin: true }, // extraModels 无单模型窗口时继承接口级窗口并标 configured: true
    ],
    p,
  );
  const byId = new Map(merged.map((m) => [m.id, m]));
  assert.equal(byId.get("m-extra-win")?.context_window, 65536);
  assert.equal(byId.get("m-extra-win")?.configured, true);
  assert.equal(byId.get("m-upstream-real")?.context_window, 96000);
  assert.equal(Boolean(byId.get("m-upstream-real")?.configured), false);
  assert.equal(byId.get("m-upstream-zero")?.context_window, 131072);
  assert.equal(Boolean(byId.get("m-upstream-zero")?.configured), false);
  assert.equal(byId.get("m-fallback-only")?.context_window, 131072);
  assert.equal(Boolean(byId.get("m-fallback-only")?.configured), false);
  assert.equal(byId.get("m-default")?.context_window, 131072);
  assert.equal(byId.get("m-default")?.configured, true);
  assert.equal(byId.get("m-extra-inherit")?.context_window, 131072);
  assert.equal(byId.get("m-extra-inherit")?.configured, true);
  assert.equal(byId.get("m-fast")?.context_window, 131072);
  assert.equal(byId.get("m-fast")?.configured, true);
  for (const m of merged) {
    assert.equal("_fallbackWin" in m, false, `_fallbackWin 不得泄漏到输出对象: ${m.id}`);
  }

  // 非自定义 / 登录模式早退路径同样必须剥除 _fallbackWin
  const early = withConfigured([{ id: "gpt-5.4", context_window: 272000, _fallbackWin: true }], { ...p, login: true });
  assert.equal(early[0].context_window, 272000);
  assert.equal("_fallbackWin" in early[0], false);
});
