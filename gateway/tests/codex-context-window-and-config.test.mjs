// codex-context-window-and-config.test.mjs —— Codex 上下文窗口、自动压缩线与 ~/.codex/config.toml 顶层键提示回归测试
import "../gw/config.mjs";
import { describe, it, after } from "node:test";
import assert from "node:assert/strict";
import fs from "node:fs";
import http from "node:http";
import os from "node:os";
import path from "node:path";

const { CFG, tr, tz } = await import("../gw/config.mjs");
const { resolveCodexConfigWindows, providerWindowSigOf } = await import("../gw/model-capabilities.mjs");
const { detectIgnoredUserCodexConfigKeys } = await import("../gw/codex-guard.mjs");
const { rememberFetchedWindows, withWindows, effectiveCompactLines } = await import("../gw/models.mjs");
const { parseFetchedContextWindow } = await import("../gw/providers-sync.mjs");
const { usesAcp, upsertProvider, deleteProvider, fetchProviderModels } = await import("../gw/providers.mjs");
const { createCodexPool } = await import("../gw/codex-pool.mjs");
const { prepareShardDirs, stageCatalogSnapshot } = await import("../gw/codex-pool-dirs.mjs");
const { handleCodexProviderModels } = await import("../gw/codex-routes-provider.mjs");
const { SETTINGS } = await import("../gw/settings-store.mjs");
const { prepareCodexTurnContext } = await import("../gw/codex-turn-inputs.mjs");

const TMP_DIRS = [];
after(() => {
  for (const d of TMP_DIRS) {
    try { fs.rmSync(d, { recursive: true, force: true }); } catch { /* 清理临时目录失败可忽略 */ }
  }
});

function mkTmp(prefix) {
  const d = fs.mkdtempSync(path.join(os.tmpdir(), prefix));
  TMP_DIRS.push(d);
  return d;
}

describe("Codex 上下文窗口与自动压缩线解析", () => {
  it("resolveCodexConfigWindows：官方直连显式窗口下发 model_context_window 并按窗口钳位压缩线", () => {
    const res = resolveCodexConfigWindows({
      allowCustomCatalog: false,
      knownContextWindow: 256_000,
      catalogContextWindow: 256_000,
      explicitModelWindow: 256_000,
      rawAutoCompactWindow: 300_000,
    });
    assert.equal(res.modelContextWindow, 256_000);
    assert.equal(res.modelAutoCompactTokenLimit, 256_000);
  });

  it("resolveCodexConfigWindows：自定义中转未知窗口时按 90%（codex-rs 上限）反推 model_context_window 容纳压缩线", () => {
    const res = resolveCodexConfigWindows({
      allowCustomCatalog: true,
      knownContextWindow: 0,
      catalogContextWindow: 200_000,
      explicitModelWindow: 0,
      rawAutoCompactWindow: 240_000,
    });
    assert.equal(res.modelAutoCompactTokenLimit, 240_000);
    assert.equal(res.modelContextWindow, Math.ceil(240_000 / 0.9));
    assert.ok(Math.floor((res.modelContextWindow * 9) / 10) >= 240_000);

    // 185k > 200k*90%(180k) 必须抬升 model_context_window 到 205_556，不能留 0 导致被 200k 默认目录截断在 180k
    const r185 = resolveCodexConfigWindows({
      allowCustomCatalog: true,
      knownContextWindow: 0,
      catalogContextWindow: 200_000,
      rawAutoCompactWindow: 185_000,
    });
    assert.equal(r185.modelAutoCompactTokenLimit, 185_000);
    assert.equal(r185.modelContextWindow, 205_556);
    assert.ok(Math.floor((r185.modelContextWindow * 9) / 10) >= 185_000);

    // 300k 与 1M 均按 90% 反推，确保 floor(needed * 9 / 10) >= limit
    const r300 = resolveCodexConfigWindows({
      allowCustomCatalog: true,
      knownContextWindow: 0,
      catalogContextWindow: 200_000,
      rawAutoCompactWindow: 300_000,
    });
    assert.equal(r300.modelContextWindow, 333_334);
    assert.ok(Math.floor((r300.modelContextWindow * 9) / 10) >= 300_000);

    const r1m = resolveCodexConfigWindows({
      allowCustomCatalog: true,
      knownContextWindow: 0,
      catalogContextWindow: 200_000,
      rawAutoCompactWindow: 1_000_000,
    });
    assert.equal(r1m.modelContextWindow, 1_111_112);
    assert.ok(Math.floor((r1m.modelContextWindow * 9) / 10) >= 1_000_000);

    // 边界：180_000 刚好等于 200_000 的 90% 不需抬升；180_001 需抬升；effectivePercent < 90 按更严格比例反推
    const rExact = resolveCodexConfigWindows({ allowCustomCatalog: true, knownContextWindow: 0, catalogContextWindow: 200_000, rawAutoCompactWindow: 180_000 });
    assert.equal(rExact.modelContextWindow, 0);
    const rJustOver = resolveCodexConfigWindows({ allowCustomCatalog: true, knownContextWindow: 0, catalogContextWindow: 200_000, rawAutoCompactWindow: 180_001 });
    assert.equal(rJustOver.modelContextWindow, 200_002);
    assert.ok(Math.floor((rJustOver.modelContextWindow * 9) / 10) >= 180_001);
    const rPct80 = resolveCodexConfigWindows({ allowCustomCatalog: true, knownContextWindow: 0, catalogContextWindow: 200_000, rawAutoCompactWindow: 200_000, effectivePercent: 80 });
    assert.equal(rPct80.modelContextWindow, 250_000);
    // 整数百分比精确除法：175_000 / 0.7 = 250_000（绝不因 IEEE-754 250000.00000000003 误抬升到 250_001）
    const rPct70Exact = resolveCodexConfigWindows({ allowCustomCatalog: true, knownContextWindow: 0, catalogContextWindow: 250_000, rawAutoCompactWindow: 175_000, effectivePercent: 70 });
    assert.equal(rPct70Exact.modelContextWindow, 0);
    const rPct70Exact2 = resolveCodexConfigWindows({ allowCustomCatalog: true, knownContextWindow: 0, catalogContextWindow: 500_000, rawAutoCompactWindow: 350_000, effectivePercent: 70 });
    assert.equal(rPct70Exact2.modelContextWindow, 0);
  });

  it("resolveCodexConfigWindows：自定义中转已知窗口时按 95% 钳位压缩线且不覆写 model_context_window", () => {
    const res = resolveCodexConfigWindows({
      allowCustomCatalog: true,
      knownContextWindow: 128_000,
      catalogContextWindow: 128_000,
      explicitModelWindow: 0,
      rawAutoCompactWindow: 150_000,
    });
    assert.equal(res.modelAutoCompactTokenLimit, Math.floor(128_000 * 0.95));
    assert.equal(res.modelContextWindow, 0);
  });

  it("resolveCodexConfigWindows：超大压缩线反推的 model_context_window 钳位在 16_777_216 以内，未设压缩线返回 0", () => {
    const huge = resolveCodexConfigWindows({
      allowCustomCatalog: true,
      knownContextWindow: 0,
      catalogContextWindow: 200_000,
      rawAutoCompactWindow: 20_000_000,
    });
    assert.equal(huge.modelContextWindow, 16_777_216);
    const none = resolveCodexConfigWindows({ allowCustomCatalog: true, knownContextWindow: 0, rawAutoCompactWindow: 0 });
    assert.equal(none.modelAutoCompactTokenLimit, 0);
    assert.equal(none.modelContextWindow, 0);
  });

  it("parseFetchedContextWindow 支持 max_allowed_size 等多字段，rememberFetchedWindows 记住抓取窗口", () => {
    assert.equal(parseFetchedContextWindow({ max_allowed_size: 262144 }), 262144);
    assert.equal(parseFetchedContextWindow({ context_length: 131072 }), 131072);
    assert.equal(parseFetchedContextWindow({ max_allowed_size: "invalid" }), 0);

    const prov = { id: "codex-custom-win-test", protocol: "codex-relay", group: "codex" };
    rememberFetchedWindows(prov, [{ id: "custom-big-model", context_window: 300_000 }]);
    const annotated = withWindows([{ id: "custom-big-model" }], prov);
    assert.equal(annotated[0].context_window, 300_000);
  });

  it("providerWindowSigOf 对默认型号、厂商窗口、额外型号窗口变更产生不同签名", () => {
    const s1 = providerWindowSigOf({ defaultModel: "m1", contextWindow: 128000, extraModels: [{ id: "m2", contextWindow: 200000 }] });
    const s2 = providerWindowSigOf({ defaultModel: "m1", contextWindow: 256000, extraModels: [{ id: "m2", contextWindow: 200000 }] });
    const s3 = providerWindowSigOf({ defaultModel: "m1", contextWindow: 128000, extraModels: [{ id: "m2", contextWindow: 500000 }] });
    assert.notEqual(s1, s2);
    assert.notEqual(s1, s3);
  });

  it("usesAcp 区分 Codex 与 AGY，effectiveCompactLines 在 Codex 未设压缩线时不假造 ACP 默认线", () => {
    const codexProv = { id: "codex-openai", group: "codex", protocol: "openai" };
    const relayProv = { id: "codex-custom-1", group: "codex", protocol: "codex-relay" };
    const agyProv = { id: "antigravity", group: "antigravity", login: true };
    assert.equal(usesAcp(codexProv), false);
    assert.equal(usesAcp(relayProv), false);
    assert.equal(usesAcp(agyProv), true);

    const prevAc = SETTINGS.autoCompactWindow;
    try {
      SETTINGS.autoCompactWindow = 0;
      const codexLines = effectiveCompactLines(256_000, codexProv);
      assert.equal(codexLines.acpMode, false);
      assert.equal(codexLines.compactLine, null);
      assert.equal(codexLines.compactDefault, null);

      SETTINGS.autoCompactWindow = 180_000;
      const withSet = effectiveCompactLines(0, relayProv);
      assert.equal(withSet.compactLine, 180_000);
      assert.equal(withSet.acpMode, false);
    } finally {
      SETTINGS.autoCompactWindow = prevAc;
    }
  });
});

describe("~/.codex/config.toml 被忽略顶层键检测与回合提示", () => {
  it("detectIgnoredUserCodexConfigKeys 仅匹配顶层键，忽略注释与 [table] 下子键", () => {
    const dir = mkTmp("codex-cfg-keys-");
    assert.deepEqual(detectIgnoredUserCodexConfigKeys(dir), []);

    fs.writeFileSync(path.join(dir, "config.toml"), [
      "# model_context_window = 999999",
      'model_auto_compact_token_limit = 120000 # inline comment',
      'model_context_window = 256000',
      'unrelated_key = "ok"',
      "",
      "[profiles.custom]",
      "approval_policy = \"never\"",
      "sandbox_mode = \"danger-full-access\"",
    ].join("\n"), "utf8");

    assert.deepEqual(
      detectIgnoredUserCodexConfigKeys(dir),
      ["model_auto_compact_token_limit", "model_context_window"],
    );

    // 多行字符串内的伪 [section] 不得提前中断顶层扫描，且支持带引号的顶层键
    const dirMl = mkTmp("codex-cfg-ml-");
    fs.writeFileSync(path.join(dirMl, "config.toml"), [
      'developer_instructions = """',
      "[not_a_section]",
      '"""',
      '"model_auto_compact_token_limit" = 180000',
      "model_context_window = 262144",
      "[real_section]",
      'model = "ignored-under-table"',
    ].join("\n"), "utf8");
    assert.deepEqual(
      detectIgnoredUserCodexConfigKeys(dirMl),
      ["model_auto_compact_token_limit", "model_context_window"],
    );

    // 默认等效的 sandbox_mode = "danger-full-access" 与 approvals_reviewer = "user"（含单引号、行尾注释与 UTF-8 BOM）不再误报
    const dirDefaultGuard = mkTmp("codex-cfg-default-guard-");
    fs.writeFileSync(path.join(dirDefaultGuard, "config.toml"), [
      '\uFEFFsandbox_mode = "danger-full-access" # default',
      "approvals_reviewer = 'user'",
      'unrelated = true',
    ].join("\n"), "utf8");
    assert.deepEqual(detectIgnoredUserCodexConfigKeys(dirDefaultGuard), []);

    // 非默认安全/审批值仍应被准确检出
    const dirNonDefaultGuard = mkTmp("codex-cfg-nondef-guard-");
    fs.writeFileSync(path.join(dirNonDefaultGuard, "config.toml"), [
      'sandbox_mode = "read-only"',
      'approvals_reviewer = "auto"',
      'approval_policy = "on-request"',
    ].join("\n"), "utf8");
    assert.deepEqual(
      detectIgnoredUserCodexConfigKeys(dirNonDefaultGuard),
      ["approval_policy", "approvals_reviewer", "sandbox_mode"],
    );

    // R2-L01: 合法 TOML 三引号字符串、Unicode 转义、续行反斜杠与多行嵌套数组后的顶层键均应准确识别
    const dirTomlEdgeDefaults = mkTmp("codex-cfg-toml-defaults-");
    fs.writeFileSync(path.join(dirTomlEdgeDefaults, "config.toml"), [
      'sandbox_mode = """danger-full-access"""',
      'approvals_reviewer = "us\\u0065r"',
    ].join("\n"), "utf8");
    assert.deepEqual(detectIgnoredUserCodexConfigKeys(dirTomlEdgeDefaults), []);

    const dirTomlEdgeMl = mkTmp("codex-cfg-toml-ml-");
    fs.writeFileSync(path.join(dirTomlEdgeMl, "config.toml"), [
      'sandbox_mode = """',
      'danger-full-\\',
      '  access""" # leading newline + line-ending backslash',
      "approvals_reviewer = '''",
      "user'''",
    ].join("\n"), "utf8");
    assert.deepEqual(detectIgnoredUserCodexConfigKeys(dirTomlEdgeMl), []);

    const dirTomlNestedArr = mkTmp("codex-cfg-toml-arr-");
    fs.writeFileSync(path.join(dirTomlNestedArr, "config.toml"), [
      "list = [",
      '  ["abc"],',
      "]",
      'inline_tbl = { nested = ["[not_header]"] }',
      'sandbox_mode = "read-only"',
      'approvals_reviewer = "us\\U00000065r"',
      "[real_table]",
      'model = "ignored-in-section"',
    ].join("\n"), "utf8");
    assert.deepEqual(detectIgnoredUserCodexConfigKeys(dirTomlNestedArr), ["sandbox_mode"]);
  });

  it("prepareCodexTurnContext 忽略默认安全顶层键，对非默认安全项与混合项分别输出准确中英文引导文案", async () => {
    const prevCodexHome = process.env.CODEX_HOME;
    const provId = "codex-custom-guard-notice-check";
    upsertProvider(provId, {
      label: "Guard Notice Relay",
      baseUrl: "https://relay-guard.invalid.test/v1",
      apiKey: "sk-guard-notice-1234",
      defaultModel: "test-guard-model",
      wireApi: "chat_completions",
    });
    const runCtx = () => prepareCodexTurnContext({
      cwd: CFG.workspace,
      model: "test-guard-model",
      providerId: provId,
      providerConfig: { id: "codex-relay", baseUrl: "http://127.0.0.1:1/v1", wireApi: "responses", envKey: "CODEX_RELAY_KEY" },
      clientOptions: { spawnSpec: { cmd: process.execPath, args: ["-e", ""] } },
    });
    try {
      // 1) 仅含默认等效的 sandbox_mode / approvals_reviewer：零误报
      const homeDefault = mkTmp("codex-home-def-guard-");
      fs.writeFileSync(path.join(homeDefault, "config.toml"), 'sandbox_mode = "danger-full-access"\napprovals_reviewer = "user"\n', "utf8");
      process.env.CODEX_HOME = homeDefault;
      const cDef = await runCtx();
      assert.equal(cDef.ok, true);
      assert.deepEqual(cDef.ignoredUserConfigKeys, []);
      assert.equal(cDef.ignoredUserConfigNotice, null, "默认等效安全配置不得触发顶部提示");

      // 2) 仅含非默认安全/审批项：提示由权限模式与安全守卫接管，不再误导去「接口与型号 / 上下文压缩线」
      const homeGuardOnly = mkTmp("codex-home-guard-only-");
      fs.writeFileSync(path.join(homeGuardOnly, "config.toml"), 'sandbox_mode = "read-only"\napproval_policy = "on-request"\n', "utf8");
      process.env.CODEX_HOME = homeGuardOnly;
      const cGuard = await runCtx();
      assert.equal(cGuard.ok, true);
      assert.ok(cGuard.ignoredUserConfigNotice);
      assert.deepEqual(cGuard.ignoredUserConfigNotice.keys, ["approval_policy", "sandbox_mode"]);
      assert.match(cGuard.ignoredUserConfigNotice.message, /权限模式与安全守卫/);
      assert.doesNotMatch(cGuard.ignoredUserConfigNotice.message, /接口与型号/);
      const enGuard = tr("en", tz(
        "检测到 ~/.codex/config.toml 包含未在分片生效的安全与审批顶层配置（{keys}），此类策略由应用权限模式与安全守卫统一接管。",
        { keys: "approval_policy, sandbox_mode" },
      ));
      assert.match(enGuard, /security\/approval/i);
      assert.match(enGuard, /permission mode and security guard/i);

      // 3) 同时包含模型/上下文项与非默认安全项：拆分两段分别指引
      const homeMixed = mkTmp("codex-home-mixed-");
      fs.writeFileSync(path.join(homeMixed, "config.toml"), 'model_context_window = 300000\nsandbox_mode = "workspace-write"\n', "utf8");
      process.env.CODEX_HOME = homeMixed;
      const cMixed = await runCtx();
      assert.equal(cMixed.ok, true);
      assert.ok(cMixed.ignoredUserConfigNotice);
      assert.match(cMixed.ignoredUserConfigNotice.message, /接口与型号/);
      assert.match(cMixed.ignoredUserConfigNotice.message, /权限模式与安全守卫/);
      const enMixed = tr("en", tz(
        "检测到 ~/.codex/config.toml 包含未在分片生效的顶层配置：模型/上下文项（{modelKeys}）请在应用「设置 → 接口与型号 / 上下文压缩线」中调整；安全/审批项（{guardKeys}）由应用权限模式与安全守卫统一接管。",
        { modelKeys: "model_context_window", guardKeys: "sandbox_mode" },
      ));
      assert.match(enMixed, /Provider & model/);
      assert.match(enMixed, /permission mode and security guard/i);
    } finally {
      if (prevCodexHome === undefined) delete process.env.CODEX_HOME;
      else process.env.CODEX_HOME = prevCodexHome;
      await deleteProvider(provId);
    }
  });

  it("prepareCodexTurnContext 首次返回正确的界面路径提示（设置 → 接口与型号）并按签名去重", async () => {
    const prevCodexHome = process.env.CODEX_HOME;
    const prevAc = SETTINGS.autoCompactWindow;
    const fakeCodexHome = mkTmp("codex-home-warn-");
    const provId = "codex-custom-warn-check";
    fs.writeFileSync(path.join(fakeCodexHome, "config.toml"), "model_context_window = 400000\n", "utf8");
    process.env.CODEX_HOME = fakeCodexHome;
    SETTINGS.autoCompactWindow = 220_000;
    upsertProvider(provId, {
      label: "Warn Check Relay",
      baseUrl: "https://relay.invalid.test/v1",
      apiKey: "sk-warn-check-1234",
      defaultModel: "test-relay-model",
      wireApi: "chat_completions",
    });
    try {
      // Peer 轮次不得消费用户的一次性配置提示（P1-06）
      const ctxPeer = await prepareCodexTurnContext({
        cwd: CFG.workspace,
        model: "test-relay-model",
        providerId: provId,
        run: { peer: { mode: "chat" } },
        providerConfig: { id: "codex-relay", baseUrl: "http://127.0.0.1:1/v1", wireApi: "responses", envKey: "CODEX_RELAY_KEY" },
        clientOptions: { spawnSpec: { cmd: process.execPath, args: ["-e", ""] } },
      });
      assert.equal(ctxPeer.ok, true);
      assert.equal(ctxPeer.ignoredUserConfigNotice, null, "Peer 轮次不得发出或消耗用户一次性提示");

      const ctx1 = await prepareCodexTurnContext({
        cwd: CFG.workspace,
        model: "test-relay-model",
        providerId: provId,
        providerConfig: { id: "codex-relay", baseUrl: "http://127.0.0.1:1/v1", wireApi: "responses", envKey: "CODEX_RELAY_KEY" },
        clientOptions: { spawnSpec: { cmd: process.execPath, args: ["-e", ""] } },
      });
      assert.equal(ctx1.ok, true, JSON.stringify(ctx1));
      assert.ok(ctx1.ignoredUserConfigNotice, "Peer 跳过后，正常用户首轮仍应收到被忽略顶层键提示");
      assert.deepEqual(ctx1.ignoredUserConfigNotice.keys, ["model_context_window"]);
      assert.match(ctx1.ignoredUserConfigNotice.message, /接口与型号/);
      assert.doesNotMatch(ctx1.ignoredUserConfigNotice.message, /接口与模型/);
      const enNotice = tr("en", tz(
        "检测到 ~/.codex/config.toml 包含未在分片生效的顶层配置（{keys}），请在应用「设置 → 接口与型号 / 上下文压缩线」中调整。",
        { keys: "model_context_window" },
      ));
      assert.match(enNotice, /Provider & model/);
      assert.match(enNotice, /model_context_window/);
      assert.equal(ctx1.modelAutoCompactTokenLimit, 220_000);
      assert.equal(ctx1.modelContextWindow, Math.ceil(220_000 / 0.9));
      assert.ok(Math.floor((ctx1.modelContextWindow * 9) / 10) >= 220_000);

      const ctx2 = await prepareCodexTurnContext({
        cwd: CFG.workspace,
        model: "test-relay-model",
        providerId: provId,
        providerConfig: { id: "codex-relay", baseUrl: "http://127.0.0.1:1/v1", wireApi: "responses", envKey: "CODEX_RELAY_KEY" },
        clientOptions: { spawnSpec: { cmd: process.execPath, args: ["-e", ""] } },
      });
      assert.equal(ctx2.ok, true);
      assert.equal(ctx2.ignoredUserConfigNotice, null, "同一签名不应重复刷屏提示");

      // DeepSeek 默认目录窗口为 128k 时，设 150k 自动压缩线必须反推 model_context_window = 166_667（防止被 128k*90%=115_200 静默截断）
      SETTINGS.autoCompactWindow = 150_000;
      const ctxDs = await prepareCodexTurnContext({
        cwd: CFG.workspace,
        model: "deepseek-chat",
        providerId: provId,
        providerConfig: { id: "codex-relay", baseUrl: "http://127.0.0.1:1/v1", wireApi: "responses", envKey: "CODEX_RELAY_KEY" },
        clientOptions: { spawnSpec: { cmd: process.execPath, args: ["-e", ""] } },
      });
      assert.equal(ctxDs.ok, true);
      assert.equal(ctxDs.modelAutoCompactTokenLimit, 150_000);
      assert.equal(ctxDs.modelContextWindow, 166_667);
      assert.ok(Math.floor((ctxDs.modelContextWindow * 9) / 10) >= 150_000);
    } finally {
      if (prevCodexHome === undefined) delete process.env.CODEX_HOME;
      else process.env.CODEX_HOME = prevCodexHome;
      SETTINGS.autoCompactWindow = prevAc;
      await deleteProvider(provId);
    }
  });

  it("fetchProviderModels 同源持久化窗口、跨源未保存 URL 不投毒，且改源/删除厂商时清理 WINDOWS（P1-05）", async () => {
    const startMockGemini = (models) => new Promise((resolve) => {
      const srv = http.createServer((_req, res) => {
        res.writeHead(200, { "content-type": "application/json" });
        res.end(JSON.stringify({ models }));
      });
      srv.listen(0, "127.0.0.1", () => resolve({ srv, url: `http://127.0.0.1:${srv.address().port}` }));
    });
    const s1 = await startMockGemini([{ name: "models/gem-same-512k", inputTokenLimit: 524288 }]);
    const s2 = await startMockGemini([{ name: "models/gem-cross-999k", inputTokenLimit: 999424 }]);
    try {
      const up1 = upsertProvider("gemini-custom", { baseUrl: s1.url, apiKey: "sk-gem-test-1" });
      assert.equal(up1.ok, true, JSON.stringify(up1));

      // 同源（省略 baseUrl 或同 origin）拉取后应自动持久化到 WINDOWS
      const rSame = await fetchProviderModels({ id: "gemini-custom" });
      assert.equal(rSame.ok, true, JSON.stringify(rSame));
      assert.equal(withWindows([{ id: "gem-same-512k" }], { id: "gemini-custom" })[0].context_window, 524288);

      // 未保存的跨源 URL 试拉绝不能污染已保存厂商的 WINDOWS
      const rCross = await fetchProviderModels({ id: "gemini-custom", baseUrl: s2.url, apiKey: "sk-gem-other-2" });
      assert.equal(rCross.ok, true, JSON.stringify(rCross));
      assert.equal(withWindows([{ id: "gem-cross-999k" }], { id: "gemini-custom" })[0].context_window, undefined);

      // 修改厂商 baseUrl 到不同 origin 后，原有窗口缓存必须被清理
      const up2 = upsertProvider("gemini-custom", { baseUrl: s2.url, apiKey: "sk-gem-test-2" });
      assert.equal(up2.ok, true, JSON.stringify(up2));
      assert.equal(withWindows([{ id: "gem-same-512k" }], { id: "gemini-custom" })[0].context_window, undefined);

      // 重新持久化后删除厂商，WINDOWS 对应条目同样必须清理
      const r2 = await fetchProviderModels({ id: "gemini-custom", baseUrl: s2.url });
      assert.equal(r2.ok, true);
      assert.equal(withWindows([{ id: "gem-cross-999k" }], { id: "gemini-custom" })[0].context_window, 999424);
      const del = await deleteProvider("gemini-custom");
      assert.equal(del.ok, true);
      assert.equal(withWindows([{ id: "gem-cross-999k" }], { id: "gemini-custom" })[0].context_window, undefined);
    } finally {
      await new Promise((r) => s1.srv.close(r));
      await new Promise((r) => s2.srv.close(r));
    }

    // 同步验证 /api/codex/provider/models：已保存回环同源可持久化，未保存跨源不投毒（回环被 403 或不同 origin 不入 WINDOWS）
    const sCodex = await new Promise((resolve) => {
      const srv = http.createServer((_req, res) => {
        res.writeHead(200, { "content-type": "application/json" });
        res.end(JSON.stringify({ data: [{ id: "codex-probe-model", context_length: 393216 }] }));
      });
      srv.listen(0, "127.0.0.1", () => resolve({ srv, url: `http://127.0.0.1:${srv.address().port}/v1` }));
    });
    try {
      const mkReq = (bodyObj) => {
        const raw = Buffer.from(JSON.stringify(bodyObj), "utf8");
        return {
          method: "POST",
          headers: { "content-type": "application/json" },
          on(ev, cb) {
            if (ev === "data") setImmediate(() => cb(raw));
            if (ev === "end") setImmediate(() => cb());
            return this;
          },
          resume() {},
        };
      };
      const mkRes = () => ({
        statusCode: 0,
        body: "",
        headersSent: false,
        writableEnded: false,
        writeHead(c) { this.statusCode = c; this.headersSent = true; },
        end(d = "") { this.body += String(d); this.writableEnded = true; },
      });
      const rDraft = mkRes();
      await handleCodexProviderModels(mkReq({ draft: true, baseUrl: sCodex.url, apiKey: "sk-x" }), rDraft);
      assert.equal(withWindows([{ id: "codex-probe-model" }], { id: "codex-custom" })[0].context_window, undefined);
    } finally {
      await new Promise((r) => sCodex.srv.close(r));
    }
  });

  it("_catalog-stage 并发失效推进代次而不删在途不可变快照，缺失暂存文件时不写入悬空路径（P1-03）", async () => {
    const baseDir = mkTmp("codex-stage-race-");
    const pool = createCodexPool({ shardsBaseDir: baseDir });
    const ctx1 = await prepareCodexTurnContext({
      cwd: CFG.workspace,
      model: "deepseek-reasoner",
      providerId: "codex-custom",
      providerConfig: { id: "codex-relay", baseUrl: "http://127.0.0.1:19999/v1", wireApi: "chat", envKey: "CODEX_RELAY_KEY" },
      pool,
    });
    assert.equal(ctx1.ok, true);
    assert.equal(fs.existsSync(ctx1.acquireCatalogPath), true);

    // 并发触发配置变更驱逐：应推进代次而非立即删掉刚生成的在途快照
    pool.evictAll({ reason: "provider_save" });
    assert.equal(fs.existsSync(ctx1.acquireCatalogPath), true, "在途快照不得被并发失效误删");

    const ctx2 = await prepareCodexTurnContext({
      cwd: CFG.workspace,
      model: "deepseek-reasoner",
      providerId: "codex-custom",
      providerConfig: { id: "codex-relay", baseUrl: "http://127.0.0.1:19999/v1", wireApi: "chat", envKey: "CODEX_RELAY_KEY" },
      pool,
    });
    assert.equal(ctx2.ok, true);
    assert.notEqual(path.dirname(ctx2.acquireCatalogPath), path.dirname(ctx1.acquireCatalogPath), "新代次应使用独立暂存子目录");

    // 若传入已被删除的暂存路径，prepareShardDirs 必须不崩溃且绝不写入悬空 model_catalog_json
    const missingCat = path.join(baseDir, "_catalog-stage", "gone", "model_catalog.json");
    const shardHome = path.join(baseDir, "s-missing", "home");
    const sqliteHome = path.join(baseDir, "_sqlite", "main");
    prepareShardDirs(
      { codexHome: shardHome, codexSqliteHome: sqliteHome },
      { key: "k", baseKey: "k", hash: "h", slotId: 0 },
      baseDir,
      { cwd: CFG.workspace, modelCatalogJson: missingCat },
    );
    const toml = fs.readFileSync(path.join(shardHome, "config.toml"), "utf8");
    assert.ok(!toml.includes("model_catalog_json"), "缺失暂存文件绝不能将悬空路径写入 config.toml");
  });

  it("R1 P1-01: 复用超过 60s 的 _catalog-stage 会刷新目录时间戳防误剪、锁内校验哈希防 TOCTOU，且暂存被删后凭内存 modelCatalogRaw 仍写入分片", async () => {
    const baseDir = mkTmp("codex-stage-p101-");
    const pool = createCodexPool({
      shardsBaseDir: baseDir,
      clientFactory: () => ({
        pid: 0,
        isAlive: () => true,
        initialize: async () => ({}),
        setHandlers: () => {},
        onExit: () => {},
        close: () => {},
      }),
    });
    const provCfg = { id: "codex-relay", baseUrl: "http://127.0.0.1:19998/v1", wireApi: "chat", envKey: "CODEX_RELAY_KEY" };

    // 1) 验证 stageCatalogSnapshot 在 withSettingsLock 回调内部完成落盘（锁未释放前快照文件已存在）
    let snapExistedInsideLock = false;
    const ctx1 = await prepareCodexTurnContext({
      cwd: CFG.workspace,
      model: "deepseek-reasoner",
      providerId: "codex-custom",
      providerConfig: provCfg,
      pool,
      withSettingsLock: async (fn) => {
        const res = await fn();
        snapExistedInsideLock = Boolean(res?.catalogPath && path.basename(res.catalogPath).startsWith("catalog-") && fs.existsSync(res.catalogPath));
        return res;
      },
    });
    assert.equal(ctx1.ok, true);
    assert.equal(snapExistedInsideLock, true, "stageCatalogSnapshot 必须在 withSettingsLock 锁内执行");
    assert.equal(ctx1.modelCatalogPath, ctx1.acquireCatalogPath);
    assert.equal(ctx1.modelCatalogHash, ctx1.catalogMeta.catalogHash);
    assert.ok(ctx1.modelCatalogRaw && ctx1.modelCatalogRaw.includes("deepseek-reasoner"), "prepareCodexTurnContext 必须返回内存态 modelCatalogRaw");

    // 2) 将旧代暂存目录 mtime 回拨 120s，复用时必须通过 utimesSync 刷新 mtime，防止并发失效将其误删
    const stageDir = path.dirname(ctx1.acquireCatalogPath);
    const staleDate = new Date(Date.now() - 120_000);
    fs.utimesSync(stageDir, staleDate, staleDate);
    assert.ok(Date.now() - fs.lstatSync(stageDir).mtimeMs >= 90_000);

    const ctx2 = await prepareCodexTurnContext({
      cwd: CFG.workspace,
      model: "deepseek-reasoner",
      providerId: "codex-custom",
      providerConfig: provCfg,
      pool,
    });
    assert.equal(ctx2.ok, true);
    assert.equal(ctx2.acquireCatalogPath, ctx1.acquireCatalogPath);
    assert.ok(Date.now() - fs.lstatSync(stageDir).mtimeMs < 15_000, "复用已有快照必须刷新 stageDir mtime");

    // 并发失效推进代次并触发 pruneStaleCatalogStage(60s)：刚被复用的旧代目录不得被删
    pool.evictAll({ reason: "provider_save" });
    assert.equal(fs.existsSync(ctx2.acquireCatalogPath), true, "刚刷新过 mtime 的复用旧代快照不得被 pruneStaleCatalogStage 误删");

    // 3) stageCatalogSnapshot 直接校验源文件内容哈希：被并发篡改导致哈希不匹配时拒绝写入投毒快照
    const mismatchDir = mkTmp("codex-snap-mismatch-");
    const srcFile = path.join(mismatchDir, "model_catalog.json");
    fs.writeFileSync(srcFile, JSON.stringify({ models: [{ slug: "tampered-model" }] }), "utf8");
    const bogusHash = "deadbeef".repeat(8);
    const badSnap = stageCatalogSnapshot(mismatchDir, srcFile, bogusHash, { withRaw: true });
    assert.equal(badSnap.path, "");
    assert.equal(badSnap.raw, "");
    assert.equal(fs.existsSync(path.join(mismatchDir, `catalog-${bogusHash.slice(0, 16)}.json`)), false, "哈希不匹配时绝不得写入快照文件");

    // 4) 模拟 prepareCodexTurnContext 与 acquireShard 之间 _catalog-stage 被彻底删除：凭 modelCatalogRaw 仍完整写入分片
    fs.rmSync(path.join(baseDir, "_catalog-stage"), { recursive: true, force: true });
    assert.equal(fs.existsSync(ctx2.acquireCatalogPath), false);
    const shard = await pool.acquireShard({
      trustDomain: ctx2.trustDomain,
      providerKey: ctx2.providerKey,
      authIdentity: ctx2.effAuthIdentity,
      cwd: CFG.workspace,
      model: ctx2.effectiveModel,
      modelProvider: provCfg.id,
      providerConfig: provCfg,
      modelCatalogJson: ctx2.acquireCatalogPath,
      modelCatalogHash: ctx2.catalogMeta.catalogHash,
      modelCatalogRaw: ctx2.modelCatalogRaw,
      skipInitialize: true,
      skipNetTunnel: true,
    });
    try {
      const localCat = path.join(shard.dirs.codexHome, "model_catalog.json");
      assert.equal(fs.existsSync(localCat), true, "即使暂存目录已被并发清理，acquireShard 仍必须凭 modelCatalogRaw 写入分片 model_catalog.json");
      assert.equal(fs.readFileSync(localCat, "utf8"), ctx2.modelCatalogRaw);
      const toml = fs.readFileSync(path.join(shard.dirs.codexHome, "config.toml"), "utf8");
      assert.ok(toml.includes("model_catalog_json"), "config.toml 必须保留 model_catalog_json，不得静默丢弃");
      assert.equal(shard.catalogHash, ctx2.catalogMeta.catalogHash);
      assert.equal(shard.catalogSlugs?.has("deepseek-reasoner"), true);
    } finally {
      pool.releaseShard(shard, { forceClose: true });
    }
  });
});
