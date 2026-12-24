// Models, modelcmd, login-cache invalidation & ACP compact-window regression suite (R-151 template).
//
// Migrated legacy wave suites (22/22 tests preserved, zero assertion loss):
//   - fix-c-modelcmd.test.mjs          (2 tests: C10 /autocompact clamp + C15 /model effort fallback)
//   - fix-c-models.test.mjs            (11 tests: C1/C3/C4/A4 agyEnv+syncAgySettings, C5/C8/C9/C11/C12/C17 models)
//   - fix-reg-models.test.mjs          (5 tests: F-1/R9 login-transition & logout cache invalidation, F-3/MIG-14 creds)
//   - fix-x-run-compact-window.test.mjs (4 tests: C9-2 acpAutoCompactLine + C5-2 feedAcpWindow)
import "../gw/config.mjs";
import { test, after } from "node:test";
import assert from "node:assert/strict";
import fs from "node:fs";
import path from "node:path";
import crypto from "node:crypto";
import { CFG, PATHS } from "../gw/config.mjs";
import { SETTINGS, saveSettings } from "../gw/settings-store.mjs";
import { applyProvider, keyOf, providerById, upsertProvider } from "../gw/providers.mjs";
import {
  defaultAcpCompactLine,
  defaultCompactLine,
  dropModelCache,
  effectiveAutoCompact,
  effortLevelsOf,
  fetchModels,
  learnWindow,
  normEffort,
  noteLoggedIn,
  parseAgyModelsOutput,
  providerList,
  withWindows,
} from "../gw/models.mjs";
import { agyEnv, syncAgySettings } from "../gw/claude.mjs";
import { authStatus, hasAgySessionFiles, routeLogin } from "../gw/login.mjs";
import { handleLocalCommand } from "../gw/modelcmd.mjs";
import { setSessModel } from "../gw/sessmodel.mjs";
import { acpAutoCompactLine, feedAcpWindow } from "../gw/run.mjs";
import { bindAgyEnginePorts } from "../gw/engine-agy-adapter.mjs";
import { serveRoutes } from "./fixtures/http-mock.mjs";

bindAgyEnginePorts();

const provFile = path.join(CFG.home, "ccapp-providers.json");
const provBefore = fs.existsSync(provFile) ? fs.readFileSync(provFile, "utf8") : null;
const windowsFile = PATHS.windows;
const windowsBefore = fs.existsSync(windowsFile) ? fs.readFileSync(windowsFile, "utf8") : null;
const agySettingsFile = () => path.join(CFG.home, ".gemini", "antigravity-cli", "settings.json");
const settingsBefore = (() => { try { return fs.readFileSync(agySettingsFile(), "utf8"); } catch { return null; } })();
const savedSettings = {
  model: SETTINGS.model,
  effort: SETTINGS.effort,
  autoCompactWindow: SETTINGS.autoCompactWindow,
};
const origAgy = PATHS.agy;
const CRED_DIRS = [
  path.join(CFG.home, ".gemini", "antigravity-cli"),
  path.join(CFG.home, ".config", "antigravity"),
  path.join(CFG.home, ".antigravity"),
];
const tmpDirs = [];

function writeAgySettings(obj) {
  fs.mkdirSync(path.dirname(agySettingsFile()), { recursive: true });
  fs.writeFileSync(agySettingsFile(), JSON.stringify(obj, null, 2));
}
function readAgySettings() {
  try { return JSON.parse(fs.readFileSync(agySettingsFile(), "utf8")); } catch { return null; }
}
function cleanCredDirs() {
  for (const d of CRED_DIRS) fs.rmSync(d, { recursive: true, force: true });
}

after(() => {
  PATHS.agy = origAgy;
  delete process.env.AGY_MODELS_MODE;
  cleanCredDirs();
  for (const d of tmpDirs) fs.rmSync(d, { recursive: true, force: true });
  try {
    if (provBefore === null) fs.rmSync(provFile, { force: true });
    else fs.writeFileSync(provFile, provBefore);
  } catch { /* best-effort restore */ }
  try {
    if (windowsBefore === null) fs.rmSync(windowsFile, { force: true });
    else fs.writeFileSync(windowsFile, windowsBefore);
  } catch { /* best-effort restore */ }
  try {
    if (settingsBefore === null) fs.rmSync(agySettingsFile(), { force: true });
    else {
      fs.mkdirSync(path.dirname(agySettingsFile()), { recursive: true });
      fs.writeFileSync(agySettingsFile(), settingsBefore);
    }
  } catch { /* best-effort restore */ }
  try { applyProvider(); dropModelCache(); } catch { /* best-effort restore */ }
  SETTINGS.model = savedSettings.model;
  SETTINGS.effort = savedSettings.effort;
  SETTINGS.autoCompactWindow = savedSettings.autoCompactWindow;
  saveSettings();
});

// ── 1. Migrated from fix-c-modelcmd.test.mjs (2 tests) ──

test("C10：/autocompact 50k 按 100k 下限钳制并如实回复，存的值与生效值一致", async () => {
  SETTINGS.model = null;
  SETTINGS.effort = null;
  SETTINGS.autoCompactWindow = null;
  let out = "";
  await handleLocalCommand("autocompact", "50k", (t) => { out = t; }, null);
  assert.equal(SETTINGS.autoCompactWindow, 100000, "存进设置的值应是钳制后的 100k");
  assert.equal(effectiveAutoCompact(), 100000, "生效值应与存的值一致");
  assert.ok(out.includes("已设为 **100k"), "回复应写实际生效的 100k，而不是用户填的 50k：" + out);
  assert.ok(!out.includes("已设为 **50k"), "回复不得谎称设成了 50k");
  assert.ok(out.includes("50k"), "应告诉用户填的值被钳制了");
  let out2 = "";
  await handleLocalCommand("autocompact", "2m", (t) => { out2 = t; }, null);
  assert.equal(SETTINGS.autoCompactWindow, 1000000, "2m 应按 1M 上限钳制");
  assert.ok(out2.includes("已设为 **1M"), "回复应写实际生效的 1M：" + out2);
  SETTINGS.autoCompactWindow = null;
});

test("C15：/model 切到不支持当前 effort 的模型时，高档统一最近低档降级且无可用档位不得打出 `null`", async () => {
  assert.equal(normEffort({ id: "m-low", effort: { supported_levels: ["low"], default_level: null } }, "max", { nativeModels: false, group: "third" }), "low");
  assert.equal(normEffort({ id: "m-hi", effort: { supported_levels: ["high"], default_level: null } }, "low", { nativeModels: false, group: "third" }), null);
  assert.equal(normEffort({ id: "m-none", effort: { supported_levels: [], default_level: null } }, "max", { nativeModels: false, group: "third" }), null);
  const inline = {
    data: [
      { id: "m-hi", name: "M Hi", context_window: 200000, effort: { supported_levels: ["high"], default_level: "bogus" } },
      { id: "m-big", name: "M Big", context_window: 200000, effort: { supported_levels: ["low", "high"], default_level: "high" } },
    ],
  };
  const created = upsertProvider("gemini-custom", {
    baseUrl: "https://fixture.example.invalid",
    modelsUrl: "data:application/json," + encodeURIComponent(JSON.stringify(inline)),
    defaultModel: "m-hi", fastModel: "m-hi", apiKey: "fixture-only",
  });
  assert.equal(created.ok, true, JSON.stringify(created));
  const sid = crypto.randomUUID();
  setSessModel(sid, { provider: created.id, model: "m-hi", effort: "low" });
  let out = "";
  await handleLocalCommand("model", "m-hi", (t) => { out = t; }, sid);
  assert.ok(out.includes("已切换到 **m-hi**"), "应正常切换：" + out);
  assert.ok(!out.includes("`null`"), "回复不得打出 `null`：" + out);
  assert.ok(/默认|清除/.test(out), "应说明 effort 回到了默认/被清除：" + out);
});

// ── 2. Migrated from fix-c-models.test.mjs (11 tests) ──

test("C1：非 Gemini 协议的 bearer/x-api-key 对象不得被注入为 GEMINI_API_KEY / GOOGLE_GEMINI_BASE_URL", () => {
  const glm = { id: "glm", authStyle: "bearer", baseUrl: "https://open.bigmodel.cn/api/anthropic", apiKey: "sk-test-fixture-glm-key" };
  assert.equal(String(keyOf(glm) || "").length > 0, true);
  writeAgySettings({ theme: "dark" });
  const env = agyEnv({ provider: glm });
  assert.equal(env.GEMINI_API_KEY, undefined, "GLM 的 key 不得冒充 Gemini key");
  assert.equal(env.GOOGLE_GEMINI_BASE_URL, undefined, "GLM 的 baseUrl 不得冒充 Gemini 端点");
  const ds = { id: "deepseek", authStyle: "bearer", baseUrl: "https://api.deepseek.com/anthropic", apiKey: "sk-test-fixture-deepseek-key" };
  const envDs = agyEnv({ provider: ds });
  assert.equal(envDs.GEMINI_API_KEY, undefined, "DeepSeek 的 key 不得冒充 Gemini key");
  assert.equal(envDs.GOOGLE_GEMINI_BASE_URL, undefined, "DeepSeek 的 baseUrl 不得冒充 Gemini 端点");
  const gem = { id: "gemini-key", group: "antigravity", login: false, authStyle: "gemini-api-key", baseUrl: "https://generativelanguage.googleapis.com", apiKey: "AIzaTestFixtureKey123456" };
  const envG = agyEnv({ provider: gem });
  assert.equal(envG.GEMINI_API_KEY, "AIzaTestFixtureKey123456");
  assert.equal(envG.GOOGLE_GEMINI_BASE_URL, undefined);
});

test("C3：自定义 Bearer 端点不得写出 modelProvider=gemini / gemini-api:// 自定义模型", () => {
  writeAgySettings({ theme: "dark" });
  const bearer = { id: "custom-1", custom: true, login: false, authStyle: "bearer", baseUrl: "https://proxy.example.com/anthropic", apiKey: "sk-test-fixture-bearer", defaultModel: "my-model" };
  syncAgySettings(bearer, "sk-test-fixture-bearer");
  const st = readAgySettings();
  assert.equal(st.modelProvider, undefined, "Bearer 端点不是 Gemini API Key 模式");
  assert.equal(st.customModelsConfig, undefined, "Bearer 端点不得写出 gemini-api:// 自定义模型");
  assert.equal(st.theme, "dark", "无关键要保留");
  const gemCustom = { id: "custom-2", custom: true, login: false, authStyle: "gemini-api-key", baseUrl: "https://my-gemini-proxy.example.com", apiKey: "AIzaTestFixtureKey999", defaultModel: "gemini-4-neon" };
  syncAgySettings(gemCustom, "AIzaTestFixtureKey999");
  const st2 = readAgySettings();
  assert.equal(st2.modelProvider, "gemini");
  assert.equal(st2.customModelsConfig.customModels[0].modelName, "gemini-api://my-gemini-proxy.example.com/models/gemini-4-neon");
});

test("C4：gemini-key 的 baseUrl 带 /v1beta 路径时不得写出 customModelsConfig", () => {
  writeAgySettings({ theme: "dark" });
  const p = { id: "gemini-key", group: "antigravity", login: false, authStyle: "gemini-api-key", baseUrl: "https://generativelanguage.googleapis.com/v1beta", apiKey: "AIzaTestFixtureKey123", defaultModel: "gemini-3.8-flash" };
  syncAgySettings(p, "AIzaTestFixtureKey123");
  const st = readAgySettings();
  assert.equal(st.modelProvider, "gemini", "官方 host 仍是 Gemini 模式");
  assert.equal(st.customModelsConfig, undefined, "官方 host 即使带路径也不是自定义端点");
});

test("A4：authStatus 探针不得删掉 API Key 模式的 settings.json（modelProvider/customModelsConfig）", async () => {
  const tmp = fs.mkdtempSync(path.join(CFG.home, "fix-c-a4-"));
  tmpDirs.push(tmp);
  const mockAgy = path.join(tmp, "agy");
  fs.writeFileSync(mockAgy, "#!/bin/sh\nprintf 'gemini-4-neon-high\\tGemini 4 Neon (High)\\n'\n", { mode: 0o755 });
  PATHS.agy = mockAgy;
  try {
    writeAgySettings({ modelProvider: "gemini", customModelsConfig: { customModels: [{ modelName: "gemini-api://proxy.example.com/models/my-model", label: "my-model" }] }, theme: "dark" });
    const v = await authStatus(true);
    assert.equal(v.loggedIn, true, JSON.stringify(v));
    const st = readAgySettings();
    assert.equal(st.modelProvider, "gemini", "只读探针不得删 API Key 模式的配置");
    assert.ok(st.customModelsConfig, "只读探针不得删 customModelsConfig");
    assert.equal(st.theme, "dark");
  } finally { PATHS.agy = origAgy; }
});

test("A4：agyEnv 默认仍同步（切回订阅登录时清掉 modelProvider），只在 sync:false 时跳过", () => {
  writeAgySettings({ modelProvider: "gemini", theme: "dark" });
  const loginProv = { id: "antigravity", group: "antigravity", login: true, nativeModels: true };
  const env = agyEnv({ provider: loginProv, sync: false });
  assert.equal(env.GEMINI_API_KEY, undefined);
  assert.equal(readAgySettings().modelProvider, "gemini", "sync:false 时不碰 settings.json");
  agyEnv({ provider: loginProv });
  assert.equal("modelProvider" in readAgySettings(), false, "默认同步：真切到订阅模式时清掉");
});

test("C5：parseAgyModelsOutput 不写死窗口；learnWindow 的真实窗口按厂商隔离且覆盖无厂商回退路径", () => {
  const c5Prov = { id: "c5-isolated-agy", nativeModels: true };
  const c5Other = { id: "c5-other-agy", nativeModels: true };
  const parsed = parseAgyModelsOutput(`
gemini-4-neon-high\tGemini 4 Neon (High)
claude-sonnet-4-6\tClaude Sonnet 4.6
gpt-oss-120b-medium\tGPT-OSS 120B (Medium)
`);
  assert.equal(parsed.find((m) => m.id === "claude-sonnet-4-6").context_window, 0);
  assert.equal(parsed.find((m) => m.id === "gpt-oss-120b-medium").context_window, 0);
  assert.equal(parsed.find((m) => m.id === "gemini-4-neon").context_window, 0);
  assert.equal(learnWindow({
    modelUsage: {
      "claude-sonnet-4-6": { contextWindow: 200000, maxOutputTokens: 32000 },
      "gpt-oss-120b-medium": { contextWindow: 128000, maxOutputTokens: 32000 },
      "c5-prov-suffix-m1": { contextWindow: 196000, maxOutputTokens: 16000 },
    },
  }, c5Prov), true);
  const afterWin = withWindows(parsed, c5Prov);
  assert.equal(afterWin.find((m) => m.id === "claude-sonnet-4-6").context_window, 200000);
  assert.equal(afterWin.find((m) => m.id === "gpt-oss-120b-medium").context_window, 128000);
  assert.equal(afterWin.find((m) => m.id === "gemini-4-neon").context_window, 0);

  // 跨厂商严格隔离：其他 provider id 不得读到 c5Prov 学到的窗口
  const otherWin = withWindows(parsed, c5Other);
  assert.equal(otherWin.find((m) => m.id === "claude-sonnet-4-6").context_window, 0);
  assert.equal(otherWin.find((m) => m.id === "gpt-oss-120b-medium").context_window, 0);
  assert.equal(otherWin.find((m) => m.id === "gemini-4-neon").context_window, 0);

  // 无厂商调用 withWindows(list) 可经 providerId::modelId 后缀回退命中，而不同 provider id 仍隔离为 0
  assert.equal(withWindows([{ id: "c5-prov-suffix-m1", context_window: 0 }])[0].context_window, 196000);
  assert.equal(withWindows([{ id: "c5-prov-suffix-m1", context_window: 0 }], c5Other)[0].context_window, 0);

  // 恢复无 provider id 的裸路径（learnWindow(..., { nativeModels: true }) + withWindows(bareParsed)），用唯一 c5-bare-* 避免池内碰撞
  const bareParsed = parseAgyModelsOutput(`
c5-bare-m1\tC5 Bare M1
c5-bare-m2\tC5 Bare M2
c5-bare-unknown-high\tC5 Bare Unknown (High)
`);
  assert.equal(bareParsed.find((m) => m.id === "c5-bare-m1").context_window, 0);
  assert.equal(bareParsed.find((m) => m.id === "c5-bare-m2").context_window, 0);
  assert.equal(bareParsed.find((m) => m.id === "c5-bare-unknown").context_window, 0);
  assert.equal(learnWindow({
    modelUsage: {
      "c5-bare-m1": { contextWindow: 200000, maxOutputTokens: 32000 },
      "c5-bare-m2": { contextWindow: 128000, maxOutputTokens: 32000 },
    },
  }, { nativeModels: true }), true);
  const afterBare = withWindows(bareParsed);
  assert.equal(afterBare.find((m) => m.id === "c5-bare-m1").context_window, 200000);
  assert.equal(afterBare.find((m) => m.id === "c5-bare-m1").max_output_tokens, 32000);
  assert.equal(afterBare.find((m) => m.id === "c5-bare-m2").context_window, 128000);
  assert.equal(afterBare.find((m) => m.id === "c5-bare-unknown").context_window, 0);
  const isolatedFromBare = withWindows(bareParsed, c5Other);
  assert.equal(isolatedFromBare.find((m) => m.id === "c5-bare-m1").context_window, 0);
  assert.equal(isolatedFromBare.find((m) => m.id === "c5-bare-m2").context_window, 0);
  assert.equal(isolatedFromBare.find((m) => m.id === "c5-bare-unknown").context_window, 0);
});

test("C11：parseAgyModelsOutput 只收模型行，标题/警告/旧格式显示名行都丢掉", () => {
  const out = parseAgyModelsOutput(`
Available models:
Fetching available models...
gemini-4-neon-high\tGemini 4 Neon (High)
WARNING: deprecated flag used, ignoring
ERROR: failed to load cache, continuing
Gemini 3.5 Flash (Medium)
Claude Sonnet 4.6 (Thinking)
`);
  assert.deepEqual(out.map((m) => m.id), ["gemini-4-neon"]);
  assert.deepEqual(out[0].effort.supported_levels, ["high"]);
});

test("C17：(Thinking) 固定档位模型不报全部 effort；gpt-oss-120b-medium 只报 medium", () => {
  const p = { group: "antigravity", nativeModels: true };
  const parsed = parseAgyModelsOutput(`
claude-opus-4-6-thinking\tClaude Opus 4.6 (Thinking)
claude-sonnet-4-6\tClaude Sonnet 4.6 (Thinking)
gpt-oss-120b-medium\tGPT-OSS 120B (Medium)
`);
  assert.deepEqual(effortLevelsOf(parsed.find((m) => m.id === "claude-opus-4-6-thinking"), p), []);
  assert.deepEqual(effortLevelsOf(parsed.find((m) => m.id === "claude-sonnet-4-6"), p), []);
  assert.deepEqual(effortLevelsOf(parsed.find((m) => m.id === "gpt-oss-120b-medium"), p), ["medium"]);
  assert.deepEqual(effortLevelsOf({ id: "claude-opus-4-6-thinking", effort: null }, p), []);
  assert.deepEqual(effortLevelsOf({ id: "x", name: "X (Thinking)", effort: null }, p), []);
  assert.deepEqual(effortLevelsOf({}, p), ["low", "medium", "high", "xhigh"]);
  assert.deepEqual(effortLevelsOf({ id: "gemini-4-neon", effort: { supported_levels: ["low", "high"], default_level: "high" } }, p), ["low", "high"]);
});

test("C12：agy models exit 1 但已打印清单时，仍用打印出的清单，不回落写死 fallback", async () => {
  const tmp = fs.mkdtempSync(path.join(CFG.home, "fix-c-c12-"));
  tmpDirs.push(tmp);
  const mockAgy = path.join(tmp, "agy");
  fs.writeFileSync(mockAgy, "#!/bin/sh\nprintf 'gemini-9-testmodel-high\\tGemini 9 Testmodel (High)\\n'\nexit 1\n", { mode: 0o755 });
  PATHS.agy = mockAgy;
  try {
    dropModelCache();
    const list = await fetchModels(true, providerById("antigravity"));
    assert.ok(list.some((m) => m.id === "gemini-9-testmodel"), "exit 1 也要保留 stdout 里已打印的模型：" + list.map((m) => m.id).join(","));
  } finally { PATHS.agy = origAgy; }
});

test("C8：Gemini models 列表跟进 nextPageToken，50 条之后也要拿到", async () => {
  const page1 = {
    models: Array.from({ length: 50 }, (_, i) => ({
      name: `models/gemini-test-${String(i).padStart(2, "0")}`,
      displayName: `Test ${i}`,
      inputTokenLimit: 1000000,
      outputTokenLimit: 8192,
      supportedGenerationMethods: ["generateContent"],
    })),
    nextPageToken: "page2token",
  };
  const page2 = {
    models: [{
      name: "models/gemini-test-50",
      displayName: "Test 50",
      inputTokenLimit: 1000000,
      outputTokenLimit: 8192,
      supportedGenerationMethods: ["generateContent"],
    }],
  };
  const calls = [];
  const origFetch = globalThis.fetch;
  globalThis.fetch = async (url) => {
    calls.push(String(url));
    const body = calls.length === 1 ? page1 : page2;
    return new Response(JSON.stringify(body), { status: 200, headers: { "content-type": "application/json" } });
  };
  try {
    dropModelCache();
    const p = { ...providerById("gemini-key"), apiKey: "AIzaTestFixtureKey123" };
    const list = await fetchModels(true, p, { guess: false });
    assert.equal(calls.length, 2, "第 2 页必须去拉：" + JSON.stringify(calls));
    assert.ok(calls[1].includes("pageToken=page2token"), "第 2 页用 pageToken 跟进");
    assert.equal(list.length, 51);
    assert.ok(list.some((m) => m.id === "gemini-test-50"), "第 51 个模型要能拿到");
  } finally { globalThis.fetch = origFetch; }
});

test("C9：defaultAcpCompactLine 对原生厂商也给默认线（200k→160k，128k→88k）", () => {
  const native = { nativeModels: true, group: "antigravity" };
  assert.equal(defaultCompactLine(200000, native), null);
  assert.equal(defaultAcpCompactLine(200000, native), 160000);
  assert.equal(defaultAcpCompactLine(128000, native), 88000);
  assert.equal(defaultAcpCompactLine(1048576, native), 838000);
  assert.equal(defaultAcpCompactLine(0, native), null);
  assert.equal(defaultAcpCompactLine(50000, native), null);
});

// ── 3. Migrated from fix-reg-models.test.mjs (5 tests) ──

const FALLBACK_9_SORTED = [
  "gemini-4-neon", "gemini-4-carbon", "gemini-4-argon", "gemini-4-hydrogen",
  "gemini-pro-orchestrator-neon", "gemini-3.8-flash", "claude-opus-5-5",
  "claude-sonnet-5-5", "gpt-oss-120b-medium",
].sort();
const idsOf = (list) => list.map((m) => m.id).sort();

function makeFakeAgyModelsBin(dir) {
  const script = path.join(dir, "fake-agy-models");
  fs.writeFileSync(script, `#!/bin/sh
if [ "$1" = "models" ]; then
  case "$AGY_MODELS_MODE" in
    signin)
      printf 'please sign in to view models\\n'
      exit 1 ;;
    empty)
      exit 1 ;;
    full)
      printf 'Available models:\\n'
      printf 'WARNING: using cached credentials\\n'
      printf 'Fetching available models...\\n'
      printf 'gemini-4-neon-low\\tGemini 4 Neon (Low)\\n'
      printf 'gemini-4-neon-medium\\tGemini 4 Neon (Medium)\\n'
      printf 'gemini-4-neon-high\\tGemini 4 Neon (High)\\n'
      printf 'gemini-4-neon-xhigh\\tGemini 4 Neon (XHigh)\\n'
      printf 'gemini-4-carbon-medium\\tGemini 4 Carbon (Medium)\\n'
      printf 'gemini-4-argon-high\\tGemini 4 Argon (High)\\n'
      printf 'gemini-4-hydrogen-low\\tGemini 4 Hydrogen (Low)\\n'
      printf 'gemini-pro-orchestrator-neon\\tGemini Pro Orchestrator Neon\\n'
      printf 'gemini-3.8-flash\\tGemini 3.8 Flash\\n'
      printf 'claude-opus-5-5\\tClaude Opus 5.5\\n'
      printf 'claude-sonnet-5-5\\tClaude Sonnet 5.5\\n'
      printf 'gpt-oss-120b-medium\\tGPT OSS 120B Medium\\n'
      printf 'gemini-2.5-pro\\tGemini 2.5 Pro\\n'
      printf 'gemini-3-pro-preview\\tGemini 3 Pro Preview\\n'
      printf 'gemini-2.5-flash\\tGemini 2.5 Flash\\n'
      exit 0 ;;
  esac
fi
exit 1
`, { mode: 0o755 });
  return script;
}

const regRoot = fs.mkdtempSync(path.join(CFG.home, "models-dom-reg-"));
tmpDirs.push(regRoot);
const fakeRegAgy = makeFakeAgyModelsBin(regRoot);

function resetReg() {
  cleanCredDirs();
  dropModelCache();
  noteLoggedIn(null);
  delete process.env.AGY_MODELS_MODE;
  PATHS.agy = fakeRegAgy;
}

test("F-1（R9）：登录态 false→true 跃变后，登录前缓存的 9 条 fallback 不得再服务", async () => {
  resetReg();
  try {
    const p = providerById("antigravity");
    assert.ok(p && p.login);
    process.env.AGY_MODELS_MODE = "signin";
    assert.equal((await authStatus(true)).loggedIn, false);
    process.env.AGY_MODELS_MODE = "empty";
    assert.deepEqual(idsOf(await fetchModels(true, p)), FALLBACK_9_SORTED);
    process.env.AGY_MODELS_MODE = "full";
    assert.deepEqual(idsOf(await fetchModels(false, p)), FALLBACK_9_SORTED);
    const srv = await serveRoutes(routeLogin);
    const r = await srv.getJson("/api/login/status?refresh=1");
    assert.equal(r.json.loggedIn, true, JSON.stringify(r.json));
    const afterList = await fetchModels(false, p);
    assert.equal(afterList.length, 12, JSON.stringify(idsOf(afterList)));
    for (const cliOnly of ["gemini-2.5-pro", "gemini-3-pro-preview", "gemini-2.5-flash"]) {
      assert.ok(afterList.some((m) => m.id === cliOnly), "live 清单应含 CLI 独有模型 " + cliOnly);
    }
  } finally { PATHS.agy = origAgy; }
});

test("F-1 对照：缓存本身仍按 10 分钟工作——未登录时 refresh=1 与 dropModelCache() 才能拿到 live", async () => {
  resetReg();
  try {
    const p = providerById("antigravity");
    process.env.AGY_MODELS_MODE = "empty";
    assert.deepEqual(idsOf(await fetchModels(true, p)), FALLBACK_9_SORTED);
    process.env.AGY_MODELS_MODE = "full";
    assert.deepEqual(idsOf(await fetchModels(false, p)), FALLBACK_9_SORTED);
    assert.equal((await fetchModels(true, p)).length, 12);
    dropModelCache();
    assert.equal((await fetchModels(false, p)).length, 12);
  } finally { PATHS.agy = origAgy; }
});

test("F-1：登录态不变时轮询 /api/login/status 不清缓存（10 分钟缓存仍有效）", async () => {
  resetReg();
  try {
    const p = providerById("antigravity");
    process.env.AGY_MODELS_MODE = "signin";
    assert.equal((await authStatus(true)).loggedIn, false);
    process.env.AGY_MODELS_MODE = "empty";
    assert.deepEqual(idsOf(await fetchModels(true, p)), FALLBACK_9_SORTED);
    process.env.AGY_MODELS_MODE = "full";
    const srv = await serveRoutes(routeLogin);
    const r1 = await srv.getJson("/api/login/status?refresh=1");
    assert.equal(r1.json.loggedIn, true);
    assert.equal((await fetchModels(false, p)).length, 12);
    process.env.AGY_MODELS_MODE = "empty";
    const r2 = await srv.getJson("/api/login/status");
    assert.equal(r2.json.loggedIn, true);
    assert.equal((await fetchModels(false, p)).length, 12, "登录态不变的轮询不得清缓存");
  } finally { PATHS.agy = origAgy; }
});

test("F-1：logout 成功后模型缓存被清掉，旧账户的 live 清单不得再服务", async () => {
  resetReg();
  try {
    const p = providerById("antigravity");
    process.env.AGY_MODELS_MODE = "full";
    assert.equal((await authStatus(true)).loggedIn, true);
    assert.equal((await fetchModels(true, p)).length, 12);
    process.env.AGY_MODELS_MODE = "signin";
    const srv = await serveRoutes(routeLogin);
    const r = await srv.postJson("/api/login/logout", {});
    assert.equal(r.json.ok, true, JSON.stringify(r.json));
    assert.deepEqual(idsOf(await fetchModels(false, p)), FALLBACK_9_SORTED);
  } finally { PATHS.agy = origAgy; }
});

test("F-3（MIG-14）：凭据只在子目录时，登录探测与选单 usable 应一致为已登录", () => {
  resetReg();
  const nested = path.join(CFG.home, ".gemini", "antigravity-cli", "accounts", "default", "token.json");
  fs.mkdirSync(path.dirname(nested), { recursive: true });
  fs.writeFileSync(nested, JSON.stringify({ token: "fix-reg-models-fake" }));
  try {
    assert.equal(hasAgySessionFiles(), true);
    const p = providerList().find((x) => x.id === "antigravity");
    assert.ok(p);
    assert.equal(p.usable, true);
  } finally {
    cleanCredDirs();
    PATHS.agy = origAgy;
  }
});

// ── 4. Migrated from fix-x-run-compact-window.test.mjs (4 tests) ──

test("C9-2：未设压缩线时 ACP 默认线按窗口八成算（200k→160k、128k→88k）", () => {
  const p = providerById("antigravity");
  assert.equal(acpAutoCompactLine(200000, p), 160000);
  assert.equal(acpAutoCompactLine(128000, p), 88000);
  assert.equal(acpAutoCompactLine(1000000, p), 800000);
  assert.equal(acpAutoCompactLine(1048576, p), 838000);
  assert.equal(acpAutoCompactLine(0, p), null);
});

test("C9-2：用户显式设了压缩线时与 compactLineOf 同口径（未知窗口留原值、已知窗口取 min）", () => {
  const prev = SETTINGS.autoCompactWindow;
  const p = providerById("antigravity");
  try {
    SETTINGS.autoCompactWindow = 120000;
    assert.equal(acpAutoCompactLine(200000, p), 120000);
    SETTINGS.autoCompactWindow = 500000;
    assert.equal(acpAutoCompactLine(0, p), 500000);
    assert.equal(acpAutoCompactLine(200000, p), 200000);
  } finally {
    if (prev === undefined) delete SETTINGS.autoCompactWindow;
    else SETTINGS.autoCompactWindow = prev;
  }
});

test("C5-2：ACP 轮的 context_window 能喂给 learnWindow，之后 withWindows 认得", () => {
  const modelId = "fix-x-agy-window-model";
  assert.equal(feedAcpWindow({ model: modelId, contextWindow: 200000, provider: providerById("antigravity") }), true);
  const got = withWindows([{ id: modelId, context_window: 0 }]);
  assert.equal(got[0].context_window, 200000);
});

test("C5-2：窗口/模型缺失时不投喂", () => {
  assert.equal(feedAcpWindow({ model: "fix-x-agy-window-model", contextWindow: 0, provider: providerById("antigravity") }), false);
  assert.equal(feedAcpWindow({ model: "", contextWindow: 200000, provider: providerById("antigravity") }), false);
  assert.equal(feedAcpWindow({ model: null, contextWindow: 200000, provider: providerById("antigravity") }), false);
});
