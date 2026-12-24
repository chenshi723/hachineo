// Wave C 全面审计行为回归测试：覆盖 P1-01 / P1-07 / P1-38
import "../gw/config.mjs";
import { test } from "node:test";
import assert from "node:assert/strict";
import fs from "node:fs";
import path from "node:path";

const ROOT = path.resolve(new URL("../..", import.meta.url).pathname);

// ── P1-38: effectiveModel() 返回不含会话自身钉选的 inherited ──
test("P1-38 effectiveModel().inherited 返回真实继承默认而非当前钉选", async () => {
  const { effectiveModel, setSessModel, clearSessModel } = await import("../gw/sessmodel.mjs");
  const { PROVIDER } = await import("../gw/providers.mjs");
  const sid = "test-p1-38-" + Date.now();
  setSessModel(sid, { model: "custom-pinned-model", effort: "high" });
  try {
    const eff = effectiveModel(sid);
    assert.equal(eff.own, true);
    assert.equal(eff.model, "custom-pinned-model");
    assert.ok(eff.inherited && typeof eff.inherited === "object", "必须返回 inherited 快照");
    assert.equal(eff.inherited.provider, PROVIDER.id);
    assert.notEqual(eff.inherited.model, "custom-pinned-model", "inherited.model 不得包含会话自身的钉选");
  } finally {
    clearSessModel(sid);
  }
});

// ── P1-01 & P1-07: W^X linker64 回退与预发布版本号解析 ──
test("P1-01 / P1-07 全仓 W^X linker64 回退与 publish-devkit 预发布版本号防 NaN", () => {
  for (const rel of [
    "devkit/components/chromium/chromium-headless",
    "android/assets/bin/agy",
    "android/assets/bin/rg",
    "android/assets/pre/adb",
    "android/assets/scripts/install-agy.mjs",
    "devkit/devkit.mjs",
    "android/assets/bin/pkg.mjs",
    "devkit/devkit.json",
  ]) {
    const s = fs.readFileSync(path.join(ROOT, rel), "utf8");
    assert.ok(s.includes("/system/bin/linker64"), `${rel} 缺少 W^X /system/bin/linker64 回退`);
  }
  const pub = fs.readFileSync(path.join(ROOT, "scripts/publish-devkit.mjs"), "utf8");
  assert.match(pub, /replace\(\/-\.\*\$\/, ""\)/, "publish-devkit.mjs 应先剥离预发布后缀再拆整数");
  assert.match(pub, /Number\.isInteger/, "publish-devkit.mjs 应校验有限非负整数");
});
