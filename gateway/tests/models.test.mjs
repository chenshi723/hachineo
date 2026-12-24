// 模型清单（gw/models.mjs）：Gemini 清单猜测、型号标准化与思考档位回退逻辑，不联网
import "../gw/config.mjs";   // 放最前：没走 scripts/test.mjs（没有临时 home）就在这里拦下，下面一行都不跑
import { test, after } from "node:test";
import assert from "node:assert/strict";
import http from "node:http";
import * as modelsMod from "../gw/models.mjs";
import { effortLevelsOf, guessModelsUrls, normalizeModels } from "../gw/models.mjs";
import { clearSessModel, effectiveModel, flushSessModel, routeModels, setSessModel } from "../gw/sessmodel.mjs";
import { NEXT } from "../gw/http.mjs";
import { bindAgyEnginePorts } from "../gw/engine-agy-adapter.mjs";
bindAgyEnginePorts();

test("guessModelsUrls：只猜测 Gemini /v1beta/models 端点", () => {
  assert.deepEqual(guessModelsUrls("https://generativelanguage.googleapis.com", { gemini: true }), ["https://generativelanguage.googleapis.com/v1beta/models"]);
  assert.deepEqual(guessModelsUrls("https://proxy.example.com/v1beta"), ["https://proxy.example.com/v1beta/models"]);
  assert.deepEqual(guessModelsUrls("https://proxy.example.com/v1beta/models"), ["https://proxy.example.com/v1beta/models"]);
  assert.deepEqual(guessModelsUrls("不是网址"), []);
});

test("normalizeModels：识别 Gemini native 列表、去前缀并收敛输入模态白名单", () => {
  const list = normalizeModels({
    models: [
      { name: "models/gemini-3.8-flash", displayName: "Gemini 3.8 Flash", inputTokenLimit: 1048576, input_modalities: ["text", "image", "<script>"] },
      { name: "models/gemini-3.1-pro", inputTokenLimit: 2097152 },
    ],
  });
  assert.equal(list.length, 2);
  assert.equal(list[0].id, "gemini-3.8-flash");
  assert.equal(list[0].context_window, 1048576);
  assert.deepEqual(list[0].input_modalities, ["text", "image"]);
  assert.equal(list[1].id, "gemini-3.1-pro");
  assert.equal(list[1].context_window, 2097152);
});

test("effortLevelsOf：supported_levels 不是数组时回退默认档位，不把对象丢给 .includes", () => {
  assert.deepEqual(effortLevelsOf({ id: "m", effort: { supported_levels: { low: true } } }, { nativeModels: false }), ["low", "high", "max"]);
  assert.deepEqual(effortLevelsOf({ id: "m", effort: { supported_levels: { low: true } } }, { nativeModels: true }), ["low", "medium", "high", "xhigh", "max"]);
  assert.deepEqual(effortLevelsOf({ id: "m", effort: { supported_levels: ["low", "high"] } }, { nativeModels: false }), ["low", "high"]);
});

test("routeModels 上移至 sessmodel.mjs：models.mjs 不再导出，默认/指定模型响应对拍一致", async () => {
  assert.equal("routeModels" in modelsMod, false, "models.mjs 不得再导出或再导出 routeModels");

  const srv = http.createServer(async (req, res) => {
    const u = new URL(req.url, "http://127.0.0.1");
    if ((await routeModels(req, res, u, u.pathname)) !== NEXT) return;
    res.writeHead(404).end();
  });
  await new Promise((ok) => srv.listen(0, "127.0.0.1", ok));
  const sid = "models-route-parity-" + Date.now();
  after(() => {
    clearSessModel(sid);
    flushSessModel();
    srv.close();
  });

  const getJson = async (p) => {
    const r = await fetch(`http://127.0.0.1:${srv.address().port}${p}`);
    return { status: r.status, body: await r.json() };
  };

  // 默认会话（无 sid / 无 pin）与 effectiveModel 对拍
  const effDefault = effectiveModel("");
  const defRes = await getJson("/api/models");
  assert.equal(defRes.status, 200);
  assert.equal(defRes.body.provider, effDefault.provider);
  assert.equal(defRes.body.listProvider, effDefault.provider);
  assert.equal(defRes.body.current, effDefault.model || null);
  assert.equal(defRes.body.acpMode, true);
  assert.ok(Array.isArray(defRes.body.models) && defRes.body.models.length > 0);

  // 指定会话 pin（固定模型 + 思考强度）与 effectiveModel 对拍
  setSessModel(sid, { provider: "antigravity", model: "gemini-4-neon", effort: "high" });
  const effPinned = effectiveModel(sid);
  const pinRes = await getJson(`/api/models?sid=${encodeURIComponent(sid)}`);
  assert.equal(pinRes.status, 200);
  assert.equal(pinRes.body.provider, effPinned.provider);
  assert.equal(pinRes.body.current, "gemini-4-neon");
  assert.equal(pinRes.body.effort, effPinned.effortRun || null);
  assert.equal(pinRes.body.acpMode, true);

  // 显式查询参数覆盖（新会话未落盘前的暂存选择）
  const overRes = await getJson("/api/models?provider=gemini-key&model=gemini-3.1-pro");
  assert.equal(overRes.status, 200);
  assert.equal(overRes.body.provider, "gemini-key");
  assert.equal(overRes.body.listProvider, "gemini-key");
  assert.equal(overRes.body.current, "gemini-3.1-pro");
});
