// 纯 agy 减法重构回归守卫：端侧小模型下线后的老配置平滑升级与原生入口回归
import "../gw/config.mjs";
import { test } from "node:test";
import assert from "node:assert/strict";
import fs from "node:fs";
import path from "node:path";
import { Readable } from "node:stream";
import { execFileSync } from "node:child_process";

const ROOT = path.resolve(new URL("../..", import.meta.url).pathname);

test("Stage 1 升级兜底：老配置选了 provider=local / active=local / localMode=custom（含真实无 .gguf 后缀模型名）时平滑迁回默认不崩溃", () => {
  const home = fs.mkdtempSync(path.join(process.env.CCAPP_TMP, "pure-agy-s1-"));
  const fakePre = path.join(home, "pre");
  fs.mkdirSync(fakePre, { recursive: true });
  fs.writeFileSync(path.join(home, "ccapp-providers.json"), JSON.stringify({
    active: "local",
    providers: { local: { defaultModel: "qwen2.5-3b-instruct-q4_k_m" } },
  }));
  fs.writeFileSync(path.join(home, "ccapp-settings.json"), JSON.stringify({
    provider: null,
    model: "qwen2.5-3b-instruct-q4_k_m",
    localMode: "custom",
    permissionMode: "default",
    guard: true,
    permMigrated: 1,
  }));
  const gw = new URL("../gw/", import.meta.url).href;
  const src = `
    import fs from "node:fs";
    import path from "node:path";
    const s = await import(${JSON.stringify(gw + "settings-store.mjs")});
    const p = await import(${JSON.stringify(gw + "providers.mjs")});
    p.applyProvider();
    const modelAfterMigrate = s.SETTINGS.model;
    const diskModelAfterMigrate = JSON.parse(fs.readFileSync(path.join(${JSON.stringify(home)}, "ccapp-settings.json"), "utf8")).model;
    // 迁出后用户新选的模型不应在二次 applyProvider() 时被误清
    s.SETTINGS.model = "gemini-3.8-flash";
    p.applyProvider();
    console.log(JSON.stringify({
      active: p.PROVIDERS_CFG.active,
      providerId: p.PROVIDER.id,
      hasLocalPreset: "local" in p.PROVIDERS_CFG.providers,
      settingsProvider: s.SETTINGS.provider,
      modelAfterMigrate,
      diskModelAfterMigrate,
      settingsModelAfterPick: s.SETTINGS.model,
      hasLocalMode: "localMode" in s.SETTINGS,
      migratedFrom: p.PROVIDER_MIGRATED_FROM,
    }));
  `;
  const out = execFileSync(process.execPath, ["--input-type=module", "-e", src], {
    env: { ...process.env, CCAPP_HOME: home, HOME: home, CCAPP_PREFIX: fakePre, CCAPP_TEST: "1" },
    encoding: "utf8",
  });
  const j = JSON.parse(out.trim().split("\n").pop());
  assert.equal(j.hasLocalPreset, false, "PRESETS.local 已下线，不应再出现");
  assert.equal(j.active, "antigravity", "active=local 应回退到 antigravity");
  assert.equal(j.providerId, "antigravity", "生效厂商应切回 antigravity");
  assert.equal(j.settingsProvider, null, "老设置 provider 应为 null");
  assert.equal(j.modelAfterMigrate, null, "初次迁移应清空真实无后缀本地模型名");
  assert.equal(j.diskModelAfterMigrate, null, "初次迁移落盘应已清空无后缀本地模型名");
  assert.equal(j.settingsModelAfterPick, "gemini-3.8-flash", "初次迁移清掉旧模型后，用户新选模型应保留");
  assert.equal(j.hasLocalMode, false, "老设置 localMode 字段应清除");
  assert.equal(j.migratedFrom, "local");
  const savedProv = JSON.parse(fs.readFileSync(path.join(home, "ccapp-providers.json"), "utf8"));
  assert.equal(savedProv.active, "antigravity");
  assert.equal(savedProv.providers.local, undefined);
});

test("Stage 1 迁出保活：toFront 由 devside.mjs 导出，旧端侧文件已清理", async () => {
  const { toFront } = await import("../gw/devside.mjs");
  assert.equal(typeof toFront, "function");
  assert.equal(fs.existsSync(path.join(ROOT, "gateway/gw/local.mjs")), false);
  assert.equal(fs.existsSync(path.join(ROOT, "gateway/web/skills/local-model-mode/SKILL.md")), false);
});

test("Stage 2 死脚本清理：install-claude.mjs、bin/claude 与旧版 claude-code-versions 文档已移除", () => {
  for (const rel of [
    "android/assets/scripts/install-claude.mjs",
    "android/assets/bin/claude",
    "docs/claude-code-versions.md",
    "docs/claude-code-versions.zh-CN.md",
  ]) {
    assert.equal(fs.existsSync(path.join(ROOT, rel)), false, `${rel} 应已移除`);
  }
  const vc = fs.readFileSync(path.join(ROOT, "scripts/verify-claude.mjs"), "utf8");
  assert.doesNotMatch(vc, /install-claude\.mjs|downloads\.claude\.ai/);
});

test("Stage 3 纯 ACP 瘦身：streamfix.mjs 已删、run.mjs 无旧版 stream-json 分支、toolEnv 与纯 agy 模式生效", async () => {
  assert.equal(fs.existsSync(path.join(ROOT, "gateway/gw/streamfix.mjs")), false, "streamfix.mjs 应已移除");
  const claudeMod = await import("../gw/claude.mjs");
  const provMod = await import("../gw/providers.mjs");
  assert.equal(typeof claudeMod.toolEnv, "function");
  assert.equal(claudeMod.claudeEnv, undefined, "旧 claudeEnv 应已移除");
  assert.equal(claudeMod.settingsArgs, undefined, "旧 settingsArgs 应已移除");
  assert.equal(claudeMod.guardHooks, undefined, "旧 guardHooks 应已移除");
  assert.equal(provMod.isAgyOnlyMode(), true);
  assert.equal(provMod.usesAcp({ id: "antigravity" }), true);
  assert.equal(provMod.usesAcp(null), false);
  const env = claudeMod.toolEnv();
  assert.equal(env.AGY_CLI_DISABLE_AUTO_UPDATE, "true");
  assert.equal(env.CCAPP_TOKEN_FILE, undefined);
  const runSrc = fs.readFileSync(path.join(ROOT, "gateway/gw/run.mjs"), "utf8");
  assert.doesNotMatch(runSrc, /--output-format.*stream-json|streamfix\.mjs|bridgeSwitching/);
});

test("Stage 4 纯 agy 收口：项目/任务/会话钉选 local 自动迁回 antigravity，死路径已清", async () => {
  const cfg = await import("../gw/config.mjs");
  assert.equal("NO_BRIDGE" in cfg, false, "NO_BRIDGE 应已移除");
  assert.equal("bridge" in cfg.PATHS, false, "PATHS.bridge 应已移除");
  assert.equal(typeof cfg.PATHS.projects, "string", "Redline 3: PATHS.projects 历史会话目录须保留");

  const { setSessModel, sessModel, migrateHiddenSessionPins } = await import("../gw/sessmodel.mjs");
  setSessModel("pure-agy-local-pin", { provider: "local", model: "qwen.gguf" });
  const moved = migrateHiddenSessionPins();
  assert.ok(moved.includes("pure-agy-local-pin"));
  assert.equal(sessModel("pure-agy-local-pin").provider, "antigravity");
  assert.equal(sessModel("pure-agy-local-pin").model, "");
});
