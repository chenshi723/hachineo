// 插件列表读取失败显式返回 { ok: false }，合法空列表/数组仍正常返回
import "../gw/config.mjs";
import { test } from "node:test";
import assert from "node:assert/strict";
import fs from "node:fs";
import os from "node:os";
import path from "node:path";
import { PATHS, tr } from "../gw/config.mjs";
import { _extForTest as E } from "../gw/extensions.mjs";
import { bindAgyEnginePorts } from "../gw/engine-agy-adapter.mjs";
bindAgyEnginePorts();

function withFakeAgy(scriptBody, fn) {
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), "ext-plugins-"));
  const bin = path.join(dir, "agy");
  fs.writeFileSync(bin, `#!/bin/sh\n${scriptBody}\n`, { mode: 0o755 });
  const prevAgy = PATHS.agy;
  const prevClaude = PATHS.claude;
  PATHS.agy = bin;
  PATHS.claude = bin;
  E.resetPlugins();
  return Promise.resolve()
    .then(fn)
    .finally(() => {
      PATHS.agy = prevAgy;
      PATHS.claude = prevClaude;
      E.resetPlugins();
      fs.rmSync(dir, { recursive: true, force: true });
    });
}

test("listPlugins：CLI 非零退出即使输出 JSON 错误对象也返回 ok:false", async () => {
  await withFakeAgy('printf \'{"error":"auth expired"}\\n\'; exit 1', async () => {
    const r = await E.listPlugins();
    assert.equal(r.ok, false);
    assert.match(r.message, /auth expired/);
  });
});

test("listPlugins：CLI 退出码 0 但返回非法非数组结构时返回 ok:false", async () => {
  await withFakeAgy('printf \'{"error":"broken catalog"}\\n\'; exit 0', async () => {
    const r = await E.listPlugins();
    assert.equal(r.ok, false);
    assert.match(r.message, /broken catalog/);
  });
});

test("listPlugins：合法数组与退出码 0 空输出仍正常返回 installed", async () => {
  await withFakeAgy('printf \'[{"id":"demo","version":"1.0","enabled":true}]\\n\'; exit 0', async () => {
    const r = await E.listPlugins();
    assert.equal(r.ok, undefined);
    assert.equal(r.installed.length, 1);
    assert.equal(r.installed[0].id, "demo");
  });
  await withFakeAgy("exit 0", async () => {
    const r = await E.listPlugins();
    assert.deepEqual(r.installed, []);
  });
});

test("listPlugins：多行格式化 JSON 数组/对象不误解析为末行单对象，且复合报错可正常译为英文", async () => {
  await withFakeAgy('printf \'[\\n  {"id":"p1","version":"1.0"},\\n  {"id":"p2","version":"2.0"}\\n]\\n\'; exit 0', async () => {
    const r = await E.listPlugins();
    assert.equal(r.ok, undefined);
    assert.deepEqual(r.installed.map((x) => x.id), ["p1", "p2"]);
  });
  await withFakeAgy('printf \'{\\n  "installed": [\\n    {"id":"p1","version":"1.0"}\\n  ]\\n}\\n\'; exit 0', async () => {
    const r = await E.listPlugins();
    assert.equal(r.ok, undefined);
    assert.deepEqual(r.installed.map((x) => x.id), ["p1"]);
  });
  await withFakeAgy("exit 2", async () => {
    const r = await E.listPlugins();
    assert.equal(r.ok, false);
    assert.equal(tr("en", r.message), "Could not read: no output (exit code 2)");
  });
});
