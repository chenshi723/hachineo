// 换全局接口清空跟随项目与定时任务的旧模型名行为测试（原 a0610-main-provswitch.test.mjs 迁移，去除源码窗口断言）
// 覆盖：0.6.9 审计 195-E.1（直接函数与 POST /api/settings 换接口联调）与 195-O.2（自动压缩线夹紧）。
import { CFG } from "../gw/config.mjs";
import { test } from "node:test";
import assert from "node:assert/strict";
import fs from "node:fs";
import path from "node:path";
import { runGwScenario } from "./fixtures/tmp-env.mjs";

test("只清没单独指定接口的；指定了接口的、本来就跟随的不动；设置接口换厂商时自动清掉跟随模型", () => {
  const r = runGwScenario({
    "ccapp-projects.json": [
      { id: "pa", name: "a", path: "", model: "old-m", provider: "" },
      { id: "pb", name: "b", path: "", model: "own-m", provider: "custom-x" },
      { id: "pc", name: "c", path: "", model: "", provider: "" },
    ],
    "ccapp-sched.json": {
      tasks: [
        { id: "ta", name: "a", model: "old-m" },
        { id: "tb", name: "b", model: "own-m", provider: "custom-x" },
      ],
    },
  }, `
    import fs from "node:fs";
    import path from "node:path";
    const { CFG } = await import(GW + "/config.mjs");
    const { bindAgyEnginePorts } = await import(GW + "/engine-agy-adapter.mjs");
    bindAgyEnginePorts();
    const { clearFollowingModels, PROJECTS } = await import(GW + "/projects.mjs");
    const { clearFollowingTaskModels, _schedForTest: S } = await import(GW + "/sched.mjs");
    const { upsertProvider } = await import(GW + "/providers.mjs");
    const { routeSettings } = await import(GW + "/settings.mjs");
    const { makeMockReqRes } = await import(${JSON.stringify(new URL("./fixtures/http-mock.mjs", import.meta.url).href)});

    for (const p of PROJECTS) if (!p.path) p.path = CFG.workspace;

    // 1) 直接调用清理函数：只清没单独指定接口的
    const nProj = clearFollowingModels();
    const projAfterDirect = PROJECTS.map((p) => p.model);
    const projDiskAfterDirect = JSON.parse(fs.readFileSync(path.join(CFG.home, "ccapp-projects.json"), "utf8"))[0].model;
    const nTask = clearFollowingTaskModels();
    const schedDiskAfterDirect = JSON.parse(fs.readFileSync(path.join(CFG.home, "ccapp-sched.json"), "utf8")).tasks.map((t) => t.model);

    // 2) 重新写入跟随旧模型名，经真实 POST /api/settings 切换全局厂商，验证路由内部自动清掉项目和定时任务的旧模型
    PROJECTS[0].model = "old-via-settings";
    S.DB.tasks[0].model = "old-task-via-settings";
    upsertProvider("gemini-key", { apiKey: "sk-test-switch-fixture" });
    const { req, res, parsedUrl } = makeMockReqRes({
      method: "POST",
      url: "/api/settings",
      body: { provider: "gemini-key" },
    });
    await routeSettings(req, res, parsedUrl, parsedUrl.pathname);

    const projAfterRoute = PROJECTS.map((p) => p.model);
    const schedAfterRoute = JSON.parse(fs.readFileSync(path.join(CFG.home, "ccapp-sched.json"), "utf8")).tasks.map((t) => t.model);

    console.log(JSON.stringify({
      nProj,
      projAfterDirect,
      projDiskAfterDirect,
      nTask,
      schedDiskAfterDirect,
      routeStatus: res.statusCode,
      routeProvider: res.json()?.provider,
      projAfterRoute,
      schedAfterRoute,
    }));
  `);
  assert.equal(r.rc, 0, r.stderr);
  assert.equal(r.json.nProj, 1);
  assert.deepEqual(r.json.projAfterDirect, ["", "own-m", ""]);
  assert.equal(r.json.projDiskAfterDirect, "", "落盘");
  assert.equal(r.json.nTask, 1);
  assert.deepEqual(r.json.schedDiskAfterDirect, ["", "own-m"]);
  assert.equal(r.json.routeStatus, 200);
  assert.equal(r.json.routeProvider, "gemini-key");
  assert.deepEqual(r.json.projAfterRoute, ["", "own-m", ""], "POST /api/settings 换厂商必须清掉跟随项目旧模型");
  assert.deepEqual(r.json.schedAfterRoute, ["", "own-m"], "POST /api/settings 换厂商必须清掉跟随定时任务旧模型");
});

test("195-O.2：压缩线按实际认的 100k～1M 夹住（旧设置里存的 20k 显示成 100k）", async () => {
  const { effectiveAutoCompact, clampAutoCompact } = await import("../gw/models.mjs");
  const { SETTINGS } = await import("../gw/settings-store.mjs");
  const prev = SETTINGS.autoCompactWindow;
  try {
    SETTINGS.autoCompactWindow = 20000;
    assert.equal(effectiveAutoCompact(), 100000);
    SETTINGS.autoCompactWindow = 5e6;
    assert.equal(effectiveAutoCompact(), 1e6);
    assert.equal(clampAutoCompact(400000), 400000);
  } finally { SETTINGS.autoCompactWindow = prev; }
});

// ── Migrated from a0610-g1-titlemodel.test.mjs (1 test) ──

test("195-E.6 切厂商：model 和 titleModel 一起清掉，磁盘上也不留旧值", () => {
  const r = runGwScenario({}, `
    import fs from "node:fs";
    const { PATHS } = await import(GW + "/config.mjs");
    const { SETTINGS } = await import(GW + "/settings-store.mjs");
    const { PROVIDER, PROVIDERS_CFG } = await import(GW + "/providers.mjs");
    const { bindAgyEnginePorts } = await import(GW + "/engine-agy-adapter.mjs");
    bindAgyEnginePorts();
    const { routeSettings } = await import(GW + "/settings.mjs");
    const { makeMockReqRes } = await import(${JSON.stringify(new URL("./fixtures/http-mock.mjs", import.meta.url).href)});

    const other = Object.keys(PROVIDERS_CFG.providers).find((id) => id !== PROVIDER.id);
    SETTINGS.model = "old-provider-model";
    SETTINGS.titleModel = "old-provider-title-model";
    const { req, res, parsedUrl } = makeMockReqRes({ method: "POST", url: "/api/settings", body: { provider: other } });
    await routeSettings(req, res, parsedUrl, parsedUrl.pathname);
    const disk = JSON.parse(fs.readFileSync(PATHS.settings, "utf8"));
    console.log(JSON.stringify({
      other,
      status: res.statusCode,
      body: res.json(),
      memTitleModel: SETTINGS.titleModel,
      diskModel: disk.model,
      diskTitleModel: disk.titleModel,
    }));
  `);
  assert.equal(r.rc, 0, r.stderr);
  assert.ok(r.json.other, "测试环境里至少要有一家别的厂商");
  assert.equal(r.json.status, 200, JSON.stringify(r.json.body));
  assert.equal(r.json.body.settings.provider, r.json.other);
  assert.equal(r.json.body.settings.model, null, "旧厂商的模型名不能带过去");
  assert.equal(r.json.body.settings.titleModel, null, "旧厂商的自动起名型号不能带过去");
  assert.equal(r.json.memTitleModel, null);
  assert.equal(r.json.diskModel, null);
  assert.equal(r.json.diskTitleModel, null);
});

// ── Migrated from fix-d-settings-effort.test.mjs (1 test) ──

test("D-10 换厂商清掉 effort（连同 model / titleModel）", () => {
  const r = runGwScenario({
    "ccapp-settings.json": {
      provider: "gemini-key",
      model: "gemini-3.8-flash",
      effort: "high",
      titleModel: "gemini-3.8-flash",
      permMigrated: 1,
    },
  }, `
    const { bindAgyEnginePorts } = await import(GW + "/engine-agy-adapter.mjs");
    bindAgyEnginePorts();
    const { routeSettings } = await import(GW + "/settings.mjs");
    const { makeMockReqRes } = await import(${JSON.stringify(new URL("./fixtures/http-mock.mjs", import.meta.url).href)});

    const call = async (body) => {
      const { req, res, parsedUrl } = makeMockReqRes({
        method: body === undefined ? "GET" : "POST",
        url: "/api/settings",
        body,
      });
      await routeSettings(req, res, parsedUrl, parsedUrl.pathname);
      return { status: res.statusCode, body: res.json() };
    };
    const seed = await call(undefined);
    const switched = await call({ provider: "antigravity" });
    const after = await call(undefined);
    console.log(JSON.stringify({ seed, switched, after }));
  `);
  assert.equal(r.rc, 0, r.stderr);
  assert.equal(r.json.seed.body.effort, "high", "预置 effort 应为 high，实际: " + JSON.stringify(r.json.seed.body));
  assert.equal(r.json.switched.status, 200, JSON.stringify(r.json.switched.body));
  assert.equal(r.json.switched.body.settings.effort, null, "切厂商后 effort 必须清掉");
  assert.equal(r.json.switched.body.settings.model, null);
  assert.equal(r.json.switched.body.settings.titleModel, null);
  assert.equal(r.json.after.body.effort, null, "落盘后重读 effort 仍应是 null");
});
