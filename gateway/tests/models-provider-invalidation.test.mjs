// models-provider-invalidation.test.mjs —— 验证 model-codec.mjs 纯模块下沉与配置提交同步失效缓存（R-53）
import "../gw/config.mjs";
import { test, after } from "node:test";
import assert from "node:assert/strict";
import fs from "node:fs";
import http from "node:http";
import os from "node:os";
import path from "node:path";
import { execFileSync } from "node:child_process";
import { CFG, PATHS } from "../gw/config.mjs";
import { MODEL_ID_RE, cleanModels, extraModelsOf, normalizeModels, okWindow } from "../gw/model-codec.mjs";
import {
  applyProvider,
  deleteProvider,
  extraModelsOf as provExtraModelsOf,
  fetchProviderModels,
  MODEL_ID_RE as provModelIdRe,
  onProviderConfigCommitted,
  providerById,
  upsertProvider,
} from "../gw/providers.mjs";
import {
  cachedModels,
  dropModelCache,
  extraModelsOf as modExtraModelsOf,
  fetchModels,
  MODEL_ID_RE as modModelIdRe,
  modelsCached,
  normalizeModels as modNormalizeModels,
  rememberFetchedWindows,
  withWindows,
} from "../gw/models.mjs";

const AGY_DISK_CACHE = path.join(CFG.home, ".cache", "hachineo-agy-models.json");
const ORIG_AGY = PATHS.agy;
const inlineUrl = (list) => "data:application/json," + encodeURIComponent(JSON.stringify({ data: list }));

function resetGeminiCustom() {
  upsertProvider("gemini-custom", {
    baseUrl: "https://generativelanguage.googleapis.com",
    modelsUrl: "",
    defaultModel: "gemini-3.8-flash",
    fastModel: "gemini-3.8-flash",
    clearKey: true,
  });
  applyProvider();
  dropModelCache();
}

after(() => {
  PATHS.agy = ORIG_AGY;
  resetGeminiCustom();
});

test("1. model-codec.mjs 纯导出与 providers.mjs / models.mjs 向下再导出同源", () => {
  assert.equal(provModelIdRe, MODEL_ID_RE);
  assert.equal(modModelIdRe, MODEL_ID_RE);
  assert.equal(provExtraModelsOf, extraModelsOf);
  assert.equal(modExtraModelsOf, extraModelsOf);
  assert.equal(modNormalizeModels, normalizeModels);
  assert.equal(okWindow(1024), true);
  assert.equal(okWindow(512), false);
  assert.deepEqual(
    cleanModels([null, { id: " m1 ", name: "Model 1", context_window: -1, effort: { supported_levels: ["low", 123] } }]),
    [{ id: "m1", name: "Model 1", effort: { supported_levels: ["low"] } }]
  );
});

test("2. upsertProvider 提交后同步失效缓存世代：晚到的旧 HTTP 清单请求不能复活旧缓存", async () => {
  let releaseOld = null;
  let hits = 0;
  const srv = http.createServer((req, res) => {
    hits++;
    res.writeHead(200, { "content-type": "application/json" });
    releaseOld = () => res.end(JSON.stringify({ data: [{ id: "m-race", context_window: 1048576 }] }));
  });
  await new Promise((ok) => srv.listen(0, "127.0.0.1", ok));
  const base = `http://127.0.0.1:${srv.address().port}`;

  try {
    const init = upsertProvider("gemini-custom", {
      baseUrl: base,
      modelsUrl: base + "/v1beta/models",
      apiKey: "fixture-key-1",
      defaultModel: "m-race",
    });
    assert.equal(init.ok, true, JSON.stringify(init));
    const oldProv = providerById("gemini-custom");

    // 发起旧世代拉取并卡在服务端未返回
    const oldReq = fetchModels(true, oldProv);
    while (!releaseOld) await new Promise((r) => setTimeout(r, 5));
    assert.equal(hits, 1);

    // 不手工调 dropModelCache：直接通过 upsertProvider 提交新配置，应同步推进缓存世代并失效旧缓存
    const updated = upsertProvider("gemini-custom", {
      baseUrl: "https://example.invalid",
      modelsUrl: inlineUrl([{ id: "m-race", context_window: 131072 }]),
      apiKey: "fixture-key-2",
      defaultModel: "m-race",
    });
    assert.equal(updated.ok, true, JSON.stringify(updated));

    // 旧请求晚到返回：原调用方拿到旧响应，但绝不能写回旧缓存
    releaseOld();
    const oldList = await oldReq;
    assert.equal(oldList.find((m) => m.id === "m-race")?.context_window, 1048576);
    assert.equal(modelsCached(oldProv), false, "旧请求晚到后不得复活旧对象缓存");

    const curProv = providerById("gemini-custom");
    assert.equal(cachedModels(curProv).find((m) => m.id === "m-race")?.context_window, 131072);
    assert.equal((await fetchModels(false, curProv)).find((m) => m.id === "m-race")?.context_window, 131072);
  } finally {
    srv.close();
    resetGeminiCustom();
  }
});

test("3. upsertProvider 提交后：晚到的旧 agy CLI 探测不能复活磁盘缓存或内存缓存", async () => {
  const dir = fs.mkdtempSync(path.join(CFG.home, "r53-agy-race-"));
  const startedFlag = path.join(dir, "started");
  const releaseFlag = path.join(dir, "release");
  const fakeAgy = path.join(dir, "fake-agy");
  fs.writeFileSync(
    fakeAgy,
    `#!${process.execPath}
const fs = require("node:fs");
fs.writeFileSync(${JSON.stringify(startedFlag)}, "1");
const wait = () => {
  if (fs.existsSync(${JSON.stringify(releaseFlag)})) {
    process.stdout.write("stale-model-1 Stale Model 1\\n");
    process.exit(0);
  }
  setTimeout(wait, 10);
};
wait();
`,
    { mode: 0o755 }
  );

  try {
    PATHS.agy = fakeAgy;
    dropModelCache();
    assert.equal(fs.existsSync(AGY_DISK_CACHE), false);

    const agyProv = providerById("antigravity");
    const lateFetch = fetchModels(true, agyProv);
    while (!fs.existsSync(startedFlag)) await new Promise((r) => setTimeout(r, 10));

    // 探测在途时提交配置：同步推进世代并清空缓存
    const saved = upsertProvider("gemini-custom", {
      baseUrl: "https://example.invalid",
      modelsUrl: inlineUrl([{ id: "m-fresh", context_window: 65536 }]),
      apiKey: "fixture-key-3",
      defaultModel: "m-fresh",
    });
    assert.equal(saved.ok, true);

    // 放行旧 agy 子进程
    fs.writeFileSync(releaseFlag, "1");
    const lateList = await lateFetch;
    assert.equal(lateList[0]?.id, "stale-model-1");
    assert.equal(fs.existsSync(AGY_DISK_CACHE), false, "晚到的旧 agy 探测不得复活磁盘缓存");
    assert.equal(modelsCached(agyProv), false, "晚到的旧 agy 探测不得复活内存缓存");
  } finally {
    PATHS.agy = ORIG_AGY;
    fs.rmSync(dir, { recursive: true, force: true });
    resetGeminiCustom();
  }
});

test("4. 校验失败不触发配置提交信号；单个订阅者抛错不阻断 models.mjs 缓存失效", async () => {
  let events = 0;
  const unsubThrow = onProviderConfigCommitted(() => {
    events++;
    throw new Error("boom listener");
  });
  try {
    const ok = upsertProvider("gemini-custom", {
      baseUrl: "https://example.invalid",
      modelsUrl: inlineUrl([{ id: "m-stable", context_window: 262144 }]),
      apiKey: "fixture-key-4",
      defaultModel: "m-stable",
    });
    assert.equal(ok.ok, true);
    const p = providerById("gemini-custom");
    await fetchModels(true, p);
    assert.equal(modelsCached(p), true);

    const beforeEvents = events;
    // 校验失败不得触发提交信号，也不应清掉现有缓存
    const bad = upsertProvider("gemini-custom", { baseUrl: "ftp://invalid.example" });
    assert.equal(bad.error, "bad_baseUrl");
    assert.equal(events, beforeEvents);
    assert.equal(modelsCached(p), true);

    // 再次真实提交：即使前面的订阅者抛错，models.mjs 仍应同步收到并失效旧缓存
    const ok2 = upsertProvider("gemini-custom", {
      baseUrl: "https://example.invalid",
      modelsUrl: inlineUrl([{ id: "m-stable", context_window: 524288 }]),
      apiKey: "fixture-key-4",
      defaultModel: "m-stable",
    });
    assert.equal(ok2.ok, true);
    assert.equal(events, beforeEvents + 1);
    assert.equal(modelsCached(p), false, "订阅者异常不得阻止 models.mjs 缓存失效");
  } finally {
    unsubThrow();
    resetGeminiCustom();
  }
});

function readWindowsDisk() {
  try { return JSON.parse(fs.readFileSync(PATHS.windows, "utf8")); }
  catch { /* 尚未落盘时视为空表 */ return {}; }
}

test("5. R1 P1-02: models.mjs fetchModels 在途请求在厂商换源或删除后不得复活内存及磁盘 WINDOWS", async () => {
  const pending = [];
  const srv = http.createServer((_req, res) => {
    pending.push(() => {
      res.writeHead(200, { "content-type": "application/json" });
      res.end(JSON.stringify({ data: [{ id: "m-win-race", context_window: 524288 }] }));
    });
  });
  await new Promise((ok) => srv.listen(0, "127.0.0.1", ok));
  const base = `http://127.0.0.1:${srv.address().port}`;
  const waitHit = async (n) => {
    const deadline = Date.now() + 3000;
    while (pending.length < n && Date.now() < deadline) await new Promise((r) => setTimeout(r, 5));
    assert.ok(pending.length >= n, "预期服务端收到拉取请求");
  };

  try {
    // 场景 A：厂商换源后，晚到的旧 fetchModels 不得复活 WINDOWS
    assert.equal(upsertProvider("gemini-custom", { baseUrl: base, modelsUrl: base + "/v1beta/models", apiKey: "sk-win-1" }).ok, true);
    const oldProv = providerById("gemini-custom");
    rememberFetchedWindows(oldProv, [{ id: "m-win-race", context_window: 524288 }]);
    assert.equal(readWindowsDisk()["gemini-custom::m-win-race"]?.context_window, 524288);

    const inflightOrigin = fetchModels(true, oldProv);
    await waitHit(1);

    assert.equal(upsertProvider("gemini-custom", { baseUrl: "https://other-origin.example.invalid", modelsUrl: "", apiKey: "sk-win-2" }).ok, true);
    assert.equal(withWindows([{ id: "m-win-race" }], { id: "gemini-custom" })[0].context_window, undefined);
    assert.equal(readWindowsDisk()["gemini-custom::m-win-race"], undefined);

    pending.shift()();
    await inflightOrigin;
    assert.equal(withWindows([{ id: "m-win-race" }], { id: "gemini-custom" })[0].context_window, undefined, "换源后晚到的 fetchModels 不得复活内存 WINDOWS");
    assert.equal(readWindowsDisk()["gemini-custom::m-win-race"], undefined, "换源后晚到的 fetchModels 不得复活磁盘 WINDOWS");

    // 场景 B：删除厂商后，晚到的旧 fetchModels 不得复活 WINDOWS
    assert.equal(upsertProvider("gemini-custom", { baseUrl: base, modelsUrl: base + "/v1beta/models", apiKey: "sk-win-3" }).ok, true);
    const delProv = providerById("gemini-custom");
    const inflightDel = fetchModels(true, delProv);
    await waitHit(1);

    assert.equal((await deleteProvider("gemini-custom")).ok, true);
    pending.shift()();
    await inflightDel;
    assert.equal(withWindows([{ id: "m-win-race" }], { id: "gemini-custom" })[0].context_window, undefined, "删除厂商后晚到的 fetchModels 不得复活内存 WINDOWS");
    assert.equal(readWindowsDisk()["gemini-custom::m-win-race"], undefined, "删除厂商后晚到的 fetchModels 不得复活磁盘 WINDOWS");
  } finally {
    while (pending.length) { try { pending.shift()(); } catch { /* 清理挂起连接忽略 */ } }
    await new Promise((r) => srv.close(r));
    resetGeminiCustom();
  }
});

test("6. R1 P1-02: providers.mjs fetchProviderModels 在途请求在厂商换源或删除后不得复活 WINDOWS", async () => {
  const pending = [];
  const srv = http.createServer((_req, res) => {
    pending.push(() => {
      res.writeHead(200, { "content-type": "application/json" });
      res.end(JSON.stringify({ models: [{ name: "models/gem-stale-win", inputTokenLimit: 655360 }] }));
    });
  });
  await new Promise((ok) => srv.listen(0, "127.0.0.1", ok));
  const base = `http://127.0.0.1:${srv.address().port}`;
  const waitHit = async () => {
    const deadline = Date.now() + 3000;
    while (!pending.length && Date.now() < deadline) await new Promise((r) => setTimeout(r, 5));
    assert.ok(pending.length >= 1, "预期服务端收到 fetchProviderModels 请求");
  };

  try {
    // 换源竞态
    assert.equal(upsertProvider("gemini-custom", { baseUrl: base, apiKey: "sk-fpm-1" }).ok, true);
    const pOrigin = fetchProviderModels({ id: "gemini-custom" });
    await waitHit();
    assert.equal(upsertProvider("gemini-custom", { baseUrl: "https://changed-origin.example.invalid", apiKey: "sk-fpm-2" }).ok, true);
    pending.shift()();
    const rOrigin = await pOrigin;
    assert.equal(rOrigin.ok, true);
    assert.equal(withWindows([{ id: "gem-stale-win" }], { id: "gemini-custom" })[0].context_window, undefined, "换源后晚到的 fetchProviderModels 不得复活内存 WINDOWS");
    assert.equal(readWindowsDisk()["gemini-custom::gem-stale-win"], undefined, "换源后晚到的 fetchProviderModels 不得复活磁盘 WINDOWS");

    // 删除竞态
    assert.equal(upsertProvider("gemini-custom", { baseUrl: base, apiKey: "sk-fpm-3" }).ok, true);
    const pDel = fetchProviderModels({ id: "gemini-custom" });
    await waitHit();
    assert.equal((await deleteProvider("gemini-custom")).ok, true);
    pending.shift()();
    const rDel = await pDel;
    assert.equal(rDel.ok, true);
    assert.equal(withWindows([{ id: "gem-stale-win" }], { id: "gemini-custom" })[0].context_window, undefined, "删除后晚到的 fetchProviderModels 不得复活内存 WINDOWS");
    assert.equal(readWindowsDisk()["gemini-custom::gem-stale-win"], undefined, "删除后晚到的 fetchProviderModels 不得复活磁盘 WINDOWS");
  } finally {
    while (pending.length) { try { pending.shift()(); } catch { /* 清理挂起连接忽略 */ } }
    await new Promise((r) => srv.close(r));
    resetGeminiCustom();
  }
});

test("7. R1 P1-02: codex-routes-provider.mjs handleCodexProviderModels 在途请求在换源或删除后不得复活 WINDOWS", () => {
  const tmpHome = fs.mkdtempSync(path.join(os.tmpdir(), "p102-codex-models-"));
  const gwDir = path.resolve(path.dirname(new URL(import.meta.url).pathname), "../gw");
  const script = `
    import assert from "node:assert/strict";
    import fs from "node:fs";
    import http from "node:http";
    import { PATHS } from ${JSON.stringify(path.join(gwDir, "config.mjs"))};
    import { upsertProvider, deleteProvider } from ${JSON.stringify(path.join(gwDir, "providers.mjs"))};
    import { withWindows } from ${JSON.stringify(path.join(gwDir, "models.mjs"))};
    import { handleCodexProviderModels } from ${JSON.stringify(path.join(gwDir, "codex-routes-provider.mjs"))};
    import { bindCodexEnginePorts } from ${JSON.stringify(path.join(gwDir, "engine-codex-adapter.mjs"))};
    bindCodexEnginePorts();

    const pending = [];
    const srv = http.createServer((_req, res) => {
      pending.push(() => {
        res.writeHead(200, { "content-type": "application/json" });
        res.end(JSON.stringify({ data: [{ id: "codex-race-win", context_length: 393216 }] }));
      });
    });
    await new Promise((ok) => srv.listen(0, "127.0.0.1", ok));
    const base = "http://127.0.0.1:" + srv.address().port + "/v1";
    const mkReq = (obj) => {
      const raw = Buffer.from(JSON.stringify(obj), "utf8");
      return {
        method: "POST", headers: { "content-type": "application/json" },
        on(ev, cb) { if (ev === "data") setImmediate(() => cb(raw)); if (ev === "end") setImmediate(() => cb()); return this; },
        resume() {},
      };
    };
    const mkRes = () => ({ statusCode: 0, body: "", headersSent: false, writableEnded: false, writeHead(c) { this.statusCode = c; this.headersSent = true; }, end(d = "") { this.body += String(d); this.writableEnded = true; } });
    const waitHit = async () => {
      const deadline = Date.now() + 3000;
      while (!pending.length && Date.now() < deadline) await new Promise((r) => setTimeout(r, 5));
      assert.ok(pending.length >= 1);
    };
    const readDisk = () => { try { return JSON.parse(fs.readFileSync(PATHS.windows, "utf8")); } catch { /* 尚未落盘 */ return {}; } };

    try {
      // 1) 无竞态正常同源探测应正常记住窗口
      const created = upsertProvider(null, { create: true, label: "Race Relay", baseUrl: base, apiKey: "sk-codex-race-1" });
      assert.equal(created.ok, true, JSON.stringify(created));
      const dynId = created.id;
      const resOk = mkRes();
      const pOk = handleCodexProviderModels(mkReq({ id: dynId }), resOk);
      await waitHit();
      pending.shift()();
      await pOk;
      assert.equal(resOk.statusCode, 200);
      assert.equal(withWindows([{ id: "codex-race-win" }], { id: dynId })[0].context_window, 393216);

      // 2) 换源竞态：改源清除后，在途探测返回不得复活 WINDOWS
      const resOrigin = mkRes();
      const pOrigin = handleCodexProviderModels(mkReq({ id: dynId }), resOrigin);
      await waitHit();
      assert.equal(upsertProvider(dynId, { baseUrl: "https://new-relay.example.invalid/v1", apiKey: "sk-codex-race-2" }).ok, true);
      pending.shift()();
      await pOrigin;
      assert.equal(resOrigin.statusCode, 200);
      assert.equal(withWindows([{ id: "codex-race-win" }], { id: dynId })[0].context_window, undefined);
      assert.equal(readDisk()[dynId + "::codex-race-win"], undefined);

      // 3) 删除竞态：删除动态厂商后，在途探测返回不得复活 WINDOWS
      assert.equal(upsertProvider(dynId, { baseUrl: base, apiKey: "sk-codex-race-3" }).ok, true);
      const resDel = mkRes();
      const pDel = handleCodexProviderModels(mkReq({ id: dynId }), resDel);
      await waitHit();
      assert.equal((await deleteProvider(dynId)).ok, true);
      pending.shift()();
      await pDel;
      assert.equal(resDel.statusCode, 200);
      assert.equal(withWindows([{ id: "codex-race-win" }], { id: dynId })[0].context_window, undefined);
      assert.equal(readDisk()[dynId + "::codex-race-win"], undefined);
    } finally {
      while (pending.length) { try { pending.shift()(); } catch { /* 清理挂起连接忽略 */ } }
      await new Promise((r) => srv.close(r));
    }
  `;
  try {
    execFileSync(process.execPath, ["--input-type=module", "-e", script], {
      env: { ...process.env, CCAPP_TEST: "1", CCAPP_ENGINE: "codex", CCAPP_HOME: tmpHome, CODEX_HOME: path.join(tmpHome, ".codex") },
      stdio: "pipe",
      timeout: 15_000,
    });
  } finally {
    try { fs.rmSync(tmpHome, { recursive: true, force: true }); } catch { /* 清理临时目录忽略 */ }
  }
});
