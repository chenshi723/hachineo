import test from "node:test";
import assert from "node:assert/strict";
import fs from "node:fs";
import path from "node:path";
import { Readable } from "node:stream";

import { CFG, LIVE, PATHS } from "../gw/config.mjs";
import { QUEUE } from "../gw/queue.mjs";
import { RUNS } from "../gw/runs.mjs";
import { SETTINGS, routeSettings } from "../gw/settings.mjs";
import { routeStorage } from "../gw/storage.mjs";
import { bindAgyEnginePorts } from "../gw/engine-agy-adapter.mjs";
bindAgyEnginePorts();

// Run with scripts/test.mjs. No server/listener or live client: the routes take in-memory requests.
assert.equal(LIVE, false);
assert.match(path.basename(path.dirname(CFG.home)), /^hachineo-test-/);

async function call(route, endpoint, body) {
  const req = Readable.from(body === undefined ? [] : [Buffer.from(JSON.stringify(body))]);
  const url = new URL(endpoint, "http://fixture.invalid");
  Object.assign(req, { method: body === undefined ? "GET" : "POST", headers: {}, url: endpoint });
  let status, json;
  const res = {
    writeHead(code) { status = code; },
    end(buffer) { json = JSON.parse(buffer.toString("utf8")); },
  };
  await route(req, res, url, endpoint);
  assert.equal(status, 200);
  return json;
}

test("settings exposes the parallel cap on GET and stores only the posted policy keys", async () => {
  assert.equal(QUEUE.length, 0);
  assert.equal(RUNS.size, 0);
  const previous = structuredClone(SETTINGS);
  try {
    SETTINGS.autoCompactWindow = 400000;
    const initial = await call(routeSettings, "/api/settings");
    assert.ok(initial.maxParallelCap >= initial.maxParallel);
    assert.equal(typeof initial.idleCompaction, "boolean");
    assert.equal(initial.autoCompactWindow, 400000);

    // Simulate the provider page saving a separate compact preference before the idle-only save.
    await call(routeSettings, "/api/settings", { autoCompactWindow: 650000 });
    const idleOnly = await call(routeSettings, "/api/settings", { idleCompaction: false });
    assert.equal(idleOnly.ok, true);
    assert.equal(idleOnly.settings.idleCompaction, false);
    assert.equal(idleOnly.settings.autoCompactWindow, 650000);

    const saved = await call(routeSettings, "/api/settings", { maxParallel: 1, autoCompactWindow: null });
    await new Promise((resolve) => setImmediate(resolve)); // publish/pump with an empty fixture queue
    assert.equal(saved.ok, true);
    assert.equal(saved.settings.maxParallel, 1);
    assert.equal(saved.settings.maxParallelCap, undefined);
    assert.equal(saved.settings.autoCompactWindow, null);
    const disk = JSON.parse(fs.readFileSync(PATHS.settings, "utf8"));
    assert.equal(disk.autoCompactWindow, null);
    assert.equal(disk.idleCompaction, false);
    assert.equal(disk.maxParallel, 1);
    for (const key of ["permissionMode", "memGuard", "autoClean", "guard", "addDirs"]) {
      assert.deepEqual(disk[key], previous[key], key);
    }
  } finally {
    Object.assign(SETTINGS, previous);
    fs.rmSync(PATHS.settings, { force: true });
  }
});

test("execution reports the running mode and whether this build requires a loader", async () => {
  const vars = { CCAPP_EXEC: "loader", CCAPP_TARGET_SDK: "36" };
  const previous = Object.fromEntries(Object.keys(vars).map((key) => [key, process.env[key]]));
  try {
    Object.assign(process.env, vars);
    const info = await call(routeSettings, "/api/exec-mode");
    assert.equal(info.active, "loader");
    assert.equal(info.must, true);
  } finally {
    for (const [key, value] of Object.entries(previous)) {
      if (value === undefined) delete process.env[key];
      else process.env[key] = value;
    }
  }
});

test("storage GET returns its saved snapshot and auto-clean state without starting a scan", async () => {
  const state = path.join(CFG.home, "ccapp-storage.json");
  const snapshot = { at: 1724240300000, app: 0, device: { free: 9876543210, total: 98765432101 }, tmp: { bytes: 1536 } };
  const original = JSON.stringify({ scan: snapshot });
  fs.writeFileSync(state, original, { flag: "wx" });
  try {
    const info = await call(routeStorage, "/api/storage");
    assert.equal(info.ok, true);
    assert.equal(info.scanning, false);
    assert.deepEqual(info.scan, snapshot);
    assert.equal(info.auto.enabled, true);
    assert.equal(info.auto.every, "week");
    assert.equal(fs.readFileSync(state, "utf8"), original);
  } finally {
    fs.rmSync(state, { force: true });
  }
});
