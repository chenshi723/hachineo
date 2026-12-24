// <runtime>/.gh-proxy 单一写所有者（settings-store.mjs）与跨路由事务回滚回归测试
import "../gw/config.mjs";
import { test, after } from "node:test";
import assert from "node:assert/strict";
import fs from "node:fs";
import http from "node:http";
import path from "node:path";
import { spawnSync } from "node:child_process";
import { fileURLToPath } from "node:url";
import { CFG, PATHS } from "../gw/config.mjs";
import { NEXT } from "../gw/http.mjs";
import * as storeMod from "../gw/settings-store.mjs";
import * as pgetMod from "../gw/pget.mjs";
import { routeSettings } from "../gw/settings.mjs";
import { bindAgyEnginePorts } from "../gw/engine-agy-adapter.mjs";
bindAgyEnginePorts();

const {
  SETTINGS,
  ghProxyEnabled,
  writeGhProxyMarker,
  rollbackGhProxyMarker,
  setGhProxyPreference,
} = storeMod;

const GW_DIR = path.resolve(path.dirname(fileURLToPath(import.meta.url)), "..", "gw");
const MARKER = path.join(CFG.runtime, ".gh-proxy");

after(() => {
  try { fs.rmSync(MARKER, { force: true }); } catch { /* 清理临时代理标记 */ }
});

async function serveRoute(route) {
  const srv = http.createServer(async (req, res) => {
    const u = new URL(req.url, "http://127.0.0.1");
    if ((await route(req, res, u, u.pathname)) !== NEXT) return;
    res.writeHead(404).end();
  });
  await new Promise((ok) => srv.listen(0, "127.0.0.1", ok));
  return {
    srv,
    call: async (p, body) => {
      const r = await fetch(`http://127.0.0.1:${srv.address().port}${p}`, body === undefined ? {} : {
        method: "POST",
        headers: { "content-type": "application/json" },
        body: JSON.stringify(body),
      });
      return { status: r.status, body: await r.json() };
    },
  };
}

test("settings-store.mjs 完整拥有 .gh-proxy 读写、回滚与 syncMarker 契约", (t) => {
  fs.rmSync(MARKER, { force: true });
  SETTINGS.ghProxy = false;

  assert.equal(ghProxyEnabled(), false);

  // 1. writeGhProxyMarker(true) 写 "1\n"（与 Android Updater.java / InstallDownload.java 契约一致）
  const w1 = writeGhProxyMarker(true);
  assert.deepEqual(w1, { ok: true, touched: true, prev: false });
  assert.equal(fs.readFileSync(MARKER, "utf8"), "1\n");
  assert.equal(ghProxyEnabled(), true);

  // 2. rollbackGhProxyMarker(false) 恢复关闭态
  rollbackGhProxyMarker(false);
  assert.equal(fs.existsSync(MARKER), false);
  assert.equal(ghProxyEnabled(), false);

  // 3. writeGhProxyMarker(false) 幂等关闭，rollbackGhProxyMarker(true) 恢复开启态
  const w2 = writeGhProxyMarker(false);
  assert.deepEqual(w2, { ok: true, touched: true, prev: false });
  rollbackGhProxyMarker(true);
  assert.equal(fs.readFileSync(MARKER, "utf8"), "1\n");
  assert.equal(ghProxyEnabled(), true);

  // 4. setGhProxyPreference(false, { syncMarker: true }) 同步落盘设置与删除标记
  const rOff = setGhProxyPreference(false, { syncMarker: true });
  assert.deepEqual(rOff, { ok: true, ghProxy: false });
  assert.equal(SETTINGS.ghProxy, false);
  assert.equal(fs.existsSync(MARKER), false);
  assert.equal(JSON.parse(fs.readFileSync(PATHS.settings, "utf8")).ghProxy, false);

  // 5. setGhProxyPreference(true, { syncMarker: false }) 仅改设置文件不动 .gh-proxy（Android PREFIX 路径）
  const rNoMarker = setGhProxyPreference(true, { syncMarker: false });
  assert.deepEqual(rNoMarker, { ok: true, ghProxy: true });
  assert.equal(SETTINGS.ghProxy, true);
  assert.equal(fs.existsSync(MARKER), false, "syncMarker=false 不得写入 .gh-proxy");
  assert.equal(JSON.parse(fs.readFileSync(PATHS.settings, "utf8")).ghProxy, true);

  // 6. saveSettings() 失败时 setGhProxyPreference 同时回滚 SETTINGS.ghProxy 与 .gh-proxy
  setGhProxyPreference(false, { syncMarker: true });
  assert.equal(SETTINGS.ghProxy, false);
  assert.equal(fs.existsSync(MARKER), false);

  const origRename = fs.renameSync;
  const mock = t.mock.method(fs, "renameSync", (src, dst) => {
    if (String(dst) === PATHS.settings) throw Object.assign(new Error("EIO settings"), { code: "EIO" });
    return origRename.call(fs, src, dst);
  });
  try {
    const rFail = setGhProxyPreference(true, { syncMarker: true });
    assert.equal(rFail.ok, false);
    assert.equal(SETTINGS.ghProxy, false, "saveSettings 失败后内存 SETTINGS.ghProxy 必须回滚");
    assert.equal(fs.existsSync(MARKER), false, "saveSettings 失败后 .gh-proxy 标记必须回滚");
  } finally {
    mock.mock.restore();
  }
});

test("pget.mjs 继续重导出与 settings-store.mjs 同一引用的 ghProxyEnabled", () => {
  assert.strictEqual(pgetMod.ghProxyEnabled, storeMod.ghProxyEnabled);
});

test("POST /api/settings：不含 ghProxy 不得误删现有 .gh-proxy；落盘失败同时回滚 SETTINGS 与 .gh-proxy", async (t) => {
  const { srv, call } = await serveRoute(routeSettings);
  t.after(() => srv.close());

  // 预先开启 .gh-proxy
  const w = writeGhProxyMarker(true);
  assert.equal(w.ok, true);
  assert.equal(fs.existsSync(MARKER), true);

  // 1. 不含 "ghProxy" 的无关设置更新绝不能误删已有 .gh-proxy
  const rUnrelated = await call("/api/settings", { effort: "high" });
  assert.equal(rUnrelated.status, 200, JSON.stringify(rUnrelated.body));
  assert.equal(fs.existsSync(MARKER), true, "无关设置请求不得删除已存在的 .gh-proxy");
  assert.equal(ghProxyEnabled(), true);

  // 2. 携带 ghProxy=false 且 saveSettings() 失败时，必须返回 500 并同时回滚内存 SETTINGS 与 .gh-proxy
  const prevSettingsGhProxy = SETTINGS.ghProxy;
  const prevEffort = SETTINGS.effort;
  const origRename = fs.renameSync;
  const mock = t.mock.method(fs, "renameSync", (src, dst) => {
    if (String(dst) === PATHS.settings) throw Object.assign(new Error("EIO settings"), { code: "EIO" });
    return origRename.call(fs, src, dst);
  });
  try {
    const rFail = await call("/api/settings", { ghProxy: false, effort: "low" });
    assert.equal(rFail.status, 500, JSON.stringify(rFail.body));
    assert.ok(typeof rFail.body.error === "string" && rFail.body.error.length > 0, JSON.stringify(rFail.body));
    assert.equal(SETTINGS.ghProxy, prevSettingsGhProxy, "500 后内存 SETTINGS.ghProxy 必须回滚");
    assert.equal(SETTINGS.effort, prevEffort, "500 后内存 SETTINGS.effort 必须回滚");
    assert.equal(fs.existsSync(MARKER), true, "500 后 .gh-proxy 标记必须回滚恢复为存在");
    assert.equal(fs.readFileSync(MARKER, "utf8"), "1\n");
  } finally {
    mock.mock.restore();
  }
});

test("devside.mjs 开发端 POST /api/app/upd_set：saveSettings 失败时联动回滚 SETTINGS.ghProxy、.gh-proxy、devUpd.auto 与 .upd-auto-off", () => {
  const tmp = fs.mkdtempSync(path.join(process.env.CCAPP_TMP, "gh-proxy-devside-"));
  const home = path.join(tmp, "home");
  const runtime = path.join(tmp, "runtime");
  const ws = path.join(tmp, "ws");
  fs.mkdirSync(home, { recursive: true });
  fs.mkdirSync(runtime, { recursive: true });
  fs.mkdirSync(ws, { recursive: true });
  try {
    const env = Object.fromEntries(Object.entries(process.env).filter(([k]) => !/^(CCAPP_|CLAUDE_CODE_|ANTHROPIC_)/.test(k)));
    Object.assign(env, {
      CCAPP_TEST: "1",
      CCAPP_HOME: home,
      HOME: home,
      CCAPP_RUNTIME: runtime,
      CCAPP_WORKSPACE: ws,
    });
    const probe = `
      import fs from "node:fs";
      import http from "node:http";
      import path from "node:path";
      import { CFG, PATHS } from ${JSON.stringify(path.join(GW_DIR, "config.mjs"))};
      import { NEXT } from ${JSON.stringify(path.join(GW_DIR, "http.mjs"))};
      import { SETTINGS } from ${JSON.stringify(path.join(GW_DIR, "settings-store.mjs"))};
      import { bindAgyEnginePorts } from ${JSON.stringify(path.join(GW_DIR, "engine-agy-adapter.mjs"))};
      bindAgyEnginePorts();
      import { routeDevside } from ${JSON.stringify(path.join(GW_DIR, "devside.mjs"))};

      const srv = http.createServer(async (req, res) => {
        const u = new URL(req.url, "http://127.0.0.1");
        if ((await routeDevside(req, res, u, u.pathname)) !== NEXT) return;
        res.writeHead(404).end();
      });
      await new Promise((ok) => srv.listen(0, "127.0.0.1", ok));
      const base = "http://127.0.0.1:" + srv.address().port;

      const beforeStatus = await (await fetch(base + "/api/app/upd_status")).json();
      const origRename = fs.renameSync;
      fs.renameSync = (src, dst) => {
        if (String(dst) === PATHS.settings) throw Object.assign(new Error("EIO simulated settings fail"), { code: "EIO" });
        return origRename.call(fs, src, dst);
      };
      let setResp;
      try {
        const r = await fetch(base + "/api/app/upd_set", {
          method: "POST",
          headers: { "content-type": "application/json" },
          body: JSON.stringify({ auto: false, ghProxy: true }),
        });
        setResp = { status: r.status, body: await r.json() };
      } finally {
        fs.renameSync = origRename;
      }
      const afterStatus = await (await fetch(base + "/api/app/upd_status")).json();
      srv.close();
      console.log(JSON.stringify({
        beforeAuto: beforeStatus.auto,
        beforeGhProxy: beforeStatus.ghProxy,
        setResp,
        afterAuto: afterStatus.auto,
        afterGhProxy: afterStatus.ghProxy,
        settingsGhProxy: SETTINGS.ghProxy ?? null,
        ghProxyFileExists: fs.existsSync(path.join(CFG.runtime, ".gh-proxy")),
        updAutoOffExists: fs.existsSync(path.join(CFG.runtime, ".upd-auto-off")),
      }));
    `;
    const r = spawnSync(process.execPath, ["--input-type=module", "-e", probe], {
      env,
      encoding: "utf8",
      timeout: 30000,
    });
    assert.equal(r.status, 0, `子进程异常退出:\n${r.stderr}\n${r.stdout}`);
    const out = JSON.parse(r.stdout.trim().split("\n").filter(Boolean).pop());
    assert.equal(out.beforeAuto, true);
    assert.equal(out.beforeGhProxy, false);
    assert.equal(out.setResp.body.ok, false, JSON.stringify(out.setResp));
    assert.equal(out.afterAuto, true, "ghProxy 保存失败时必须回滚 devUpd.auto 为 true");
    assert.equal(out.afterGhProxy, false, "ghProxy 保存失败时 ghProxy 必须保持 false");
    assert.notEqual(out.settingsGhProxy, true, "SETTINGS.ghProxy 必须回滚");
    assert.equal(out.ghProxyFileExists, false, "<runtime>/.gh-proxy 必须回滚删除");
    assert.equal(out.updAutoOffExists, false, "<runtime>/.upd-auto-off 必须回滚删除");
  } finally {
    fs.rmSync(tmp, { recursive: true, force: true });
  }
});

test("静态守卫：gateway/gw/*.mjs 仅有 settings-store.mjs 读写/删除 .gh-proxy", () => {
  const files = fs.readdirSync(GW_DIR).filter((f) => f.endsWith(".mjs")).sort();
  const pathRefOwners = [];
  for (const f of files) {
    const src = fs.readFileSync(path.join(GW_DIR, f), "utf8");
    // 匹配将 ".gh-proxy" 作为独立路径字面量（单/双引号或反引号，如 path.join(..., ".gh-proxy")）
    if (/['"`]\.gh-proxy['"`]/.test(src)) {
      pathRefOwners.push(f);
    }
  }
  assert.deepEqual(pathRefOwners, ["settings-store.mjs"], "全仓 gateway/gw/ 仅允许 settings-store.mjs 持有 .gh-proxy 路径读写");
});
