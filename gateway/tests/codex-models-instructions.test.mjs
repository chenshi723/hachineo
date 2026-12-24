// codex-models-instructions.test.mjs —— 验证 Codex 动态 model/list、官方模型防误覆写、
// developer_instructions 合法 TOML 与零串台、真实 0.178.0 二进制加载及引擎感知文案切换
import { test, after } from "node:test";
import assert from "node:assert/strict";
import fs from "node:fs";
import os from "node:os";
import path from "node:path";
import { fileURLToPath } from "node:url";

const tmpRoot = fs.mkdtempSync(path.join(os.tmpdir(), "codex-models-inst-"));
const testHome = path.join(tmpRoot, "home");
const testWs = path.join(tmpRoot, "ws");
fs.mkdirSync(testHome, { recursive: true });
fs.mkdirSync(testWs, { recursive: true });
process.env.CCAPP_HOME = testHome;
process.env.CCAPP_WORKSPACE = testWs;
process.env.CCAPP_TEST = "1";
process.env.APP_ENGINE = "codex";

const { bindEnginePorts } = await import("../gw/engine-port.mjs");
const { CODEX_ENGINE_PORTS } = await import("../gw/engine-codex-adapter.mjs");
const { AGY_ENGINE_PORTS } = await import("../gw/engine-agy-adapter.mjs");
const {
  clearCodexOfficialModelCache,
  fetchCodexModelsViaRpc,
  fetchCodexOfficialModels,
  isKnownOfficialCodexModel,
  normalizeCodexModelList,
} = await import("../gw/codex-models.mjs");
const { buildCodexAndroidDeveloperInstructions } = await import("../gw/codex-instructions.mjs");
const { buildSafeConfigToml } = await import("../gw/codex-guard.mjs");
const { ensureCustomModelCatalog } = await import("../gw/codex-turn.mjs");
const { createCodexPool } = await import("../gw/codex-pool.mjs");
const { createCodexClient } = await import("../gw/codex-client.mjs");
const { effortLevelsOf, expireModelCache, fetchModels } = await import("../gw/models.mjs");
const { providerById } = await import("../gw/providers.mjs");
const { integrityNote, spoofNote } = await import("../gw/integrity.mjs");
const { tamperAck, tamperNote, tamperRecord } = await import("../gw/tamper.mjs");

after(() => {
  bindEnginePorts(null);
  clearCodexOfficialModelCache({ clearKnown: true });
  fs.rmSync(tmpRoot, { recursive: true, force: true });
});

/** 严格校验 config.toml 顶层键值（在首个 [section] 之前）并按 TOML 1.0 基本字符串解引用 */
function parseTopLevelTomlKey(tomlText, keyName) {
  const firstSectionIdx = tomlText.search(/^\s*\[/m);
  const topBlock = firstSectionIdx >= 0 ? tomlText.slice(0, firstSectionIdx) : tomlText;
  const re = new RegExp(`^${keyName}\\s*=\\s*("(?:[^"\\\\]|\\\\.)*")\\s*$`, "m");
  const m = re.exec(topBlock);
  assert.ok(m, `expected top-level TOML key "${keyName}" before any [section]`);
  // TOML 1.0 基本字符串转义集与 JSON 字符串严格兼容
  return JSON.parse(m[1]);
}

test("1. model/list RPC 分页、隐藏过滤、新世代模型(gpt-6.3-astra)与多档 effort 刷进 fetchModels 且不触发 model_catalog 误覆写", async () => {
  clearCodexOfficialModelCache({ clearKnown: true });
  expireModelCache();

  let rpcCalls = 0;
  const fakeClient = {
    isAlive: () => true,
    accountRead: async () => ({ account: { id: "acct-alpha", email: "alpha@example.com", type: "chatgpt" } }),
    modelList: async (params = {}) => {
      rpcCalls++;
      if (!params.cursor) {
        return {
          data: [
            {
              id: "gpt-6.2-sol",
              displayName: "GPT-6.2-Sol",
              hidden: false,
              isDefault: false,
              contextWindow: 512000,
              supportedReasoningEfforts: [{ reasoningEffort: "low" }, { reasoningEffort: "high" }, { reasoningEffort: "max" }],
              defaultReasoningEffort: "high",
            },
            {
              id: "hidden-internal-model",
              displayName: "Hidden Internal",
              hidden: true,
              supportedReasoningEfforts: ["low"],
            },
          ],
          nextCursor: "page-2",
        };
      }
      return {
        data: [
          {
            slug: "gpt-6.3-astra",
            displayName: "GPT-6.3-Astra",
            hidden: false,
            isDefault: true,
            contextWindow: 1000000,
            maxOutputTokens: 200000,
            inputModalities: ["text", "image", "audio"],
            supportedReasoningEfforts: [
              { reasoningEffort: "low" },
              { reasoningEffort: "medium" },
              { reasoningEffort: "high" },
              { reasoningEffort: "xhigh" },
              { reasoningEffort: "max" },
              { reasoningEffort: "ultra" },
              { reasoningEffort: "persistent" },
            ],
            defaultReasoningEffort: "low",
          },
          {
            model: "astra-omega-preview",
            displayName: "Astra Omega Preview",
            hidden: false,
            supportedReasoningEfforts: ["low", "high", "ultra"],
            defaultReasoningEffort: "high",
          },
        ],
        nextCursor: null,
      };
    },
  };

  // 注入模拟客户端进 CODEX_ENGINE_PORTS.auth.listModels，完整打通 models.mjs -> engine-port -> codex-models
  bindEnginePorts(null);
  bindEnginePorts({
    ...CODEX_ENGINE_PORTS,
    auth: {
      ...CODEX_ENGINE_PORTS.auth,
      listModels: (opts = {}) => fetchCodexOfficialModels({
        ...opts,
        client: fakeClient,
        allowColdStart: false,
        codexHome: path.join(testHome, ".codex"),
      }),
    },
  });

  const chatgptProv = providerById("codex-chatgpt");
  assert.ok(chatgptProv, "codex-chatgpt preset must exist");

  const list = await fetchModels(true, chatgptProv);
  assert.equal(rpcCalls, 2, "must paginate nextCursor across 2 pages");
  assert.equal(list.length, 3, "hidden model must be filtered out");
  assert.equal(list[0].id, "gpt-6.3-astra", "isDefault model must be ordered first");
  assert.equal(list[0].context_window, 1000000);
  assert.deepEqual(effortLevelsOf(list[0], chatgptProv), ["low", "medium", "high", "xhigh", "max", "ultra", "persistent"]);
  assert.equal(list[0].effort.default_level, "low");
  assert.ok(!list.some((m) => m.id === "hidden-internal-model"));

  // 验证官方模型已登记，非 gpt-* 命名的官方新模型（astra-omega-preview）也绝不触发 model_catalog.json 覆写
  assert.equal(isKnownOfficialCodexModel("gpt-6.3-astra"), true);
  assert.equal(isKnownOfficialCodexModel("astra-omega-preview"), true);

  const shardHome = path.join(tmpRoot, "shard-official-guard");
  assert.equal(ensureCustomModelCatalog(shardHome, "gpt-6.3-astra", { providerId: "codex-chatgpt" }), "");
  assert.equal(ensureCustomModelCatalog(shardHome, "astra-omega-preview", { providerId: "codex-chatgpt" }), "");
  assert.equal(ensureCustomModelCatalog(shardHome, "custom-openai-ft", { providerId: "codex-openai" }), "");
  assert.equal(ensureCustomModelCatalog(shardHome, "astra-omega-preview", { providerId: "codex-custom" }), "", "model/list 已知官方模型即使传 codex-custom 也不覆写");
  assert.equal(fs.existsSync(path.join(shardHome, "model_catalog.json")), false);

  // 第三方中转站未知模型（如 deepseek-flash）仍正常生成 model_catalog.json
  const customPath = ensureCustomModelCatalog(shardHome, "deepseek-flash", { providerId: "codex-custom" });
  assert.ok(customPath.endsWith("model_catalog.json"));
  assert.equal(fs.existsSync(customPath), true);

  // 同账号二次调用走缓存（不重发 RPC），切换账号后缓存隔离重新拉取
  await fetchCodexOfficialModels({ providerId: "codex-chatgpt", accountId: "acct-A", client: fakeClient, allowColdStart: false });
  const callsAfterA = rpcCalls;
  await fetchCodexOfficialModels({ providerId: "codex-chatgpt", accountId: "acct-A", client: fakeClient, allowColdStart: false });
  assert.equal(rpcCalls, callsAfterA, "same (providerId, accountId) must hit cache");
  await fetchCodexOfficialModels({ providerId: "codex-chatgpt", accountId: "acct-B", client: fakeClient, allowColdStart: false });
  assert.equal(rpcCalls, callsAfterA + 2, "different accountId must not reuse previous account cache");

  // 无限循环 cursor 防护
  let loopCalls = 0;
  const looping = await fetchCodexModelsViaRpc({
    modelList: async () => { loopCalls++; return { data: [{ id: "gpt-6.3-astra" }], nextCursor: "same-cursor" }; },
  });
  assert.equal(loopCalls, 2, "duplicate nextCursor must break pagination loop");
  assert.equal(looping.length, 1);
  assert.equal(normalizeCodexModelList([{ id: "v", visibility: "hide" }]).length, 0);
});

test("2. buildCodexAndroidDeveloperInstructions + buildSafeConfigToml 生成合法 TOML、不含反重力串台词且写入分片 config.toml", async () => {
  const devInst = buildCodexAndroidDeveloperInstructions({
    cwd: testWs,
    workspace: testWs,
    sharedDir: "/sdcard/hachineo",
    deviceSummary: "- 机型：TestPhone\n- 芯片：XRing O3\n- 内存：12.0 GB",
    envSummary: "工具包 2026.12.14\n已装模块：基础、Node.js 生态\n未装模块：Haskell（参考 TOOLS.md）\n已停用模块：Go\n已装组件：Chromium 146、7-Zip\n工具目录：/usr/bin",
  });

  // 默认静态说明（Stage 4A [20]）：不注入易变 cwd 示例、硬件型号或组件表，跨目录输出稳定
  const staticA = buildCodexAndroidDeveloperInstructions({ cwd: path.join(testWs, "sub-a"), workspace: testWs, sharedDir: "/sdcard/hachineo" });
  const staticB = buildCodexAndroidDeveloperInstructions({ cwd: path.join(testWs, "sub-b"), workspace: testWs, sharedDir: "/sdcard/hachineo" });
  assert.equal(staticA, staticB, "默认静态宿主说明不应随 cwd 变化而抖动分片指纹");
  assert.ok(!staticA.includes("sub-a"), "默认静态说明不得嵌入易变 cwd 路径示例");
  assert.match(staticA, /静态 HTML 优先直接预览/);

  // 显式传入诊断摘要覆盖时：保留全量行（至 16 行 / 600 字符）并严格清除串台词
  assert.match(devInst, /已装组件：Chromium 146/);
  assert.match(devInst, /工具目录：\/usr\/bin/);
  assert.match(devInst, /Android aarch64/);
  assert.match(devInst, /\/sdcard\/hachineo/, "共享目录真实路径不可被正则误删");
  assert.match(devInst, /\$TMPDIR/);
  assert.match(devInst, /pkg install/);
  assert.match(devInst, /-mcpu=native\+nosve/);
  assert.match(devInst, /cc-mem jobs/);
  assert.match(devInst, /enosys-run/);
  assert.match(devInst, /Shizuku uid 2000/);
  assert.match(devInst, /XRing O3/);
  assert.match(devInst, /工具包 2026\.12\.14/);

  // 严禁任何反重力 / Gemini / 旧 TOOLS.md 串台词
  for (const forbidden of [/\bagy\b/i, /Antigravity/i, /gemini-custom/i, /ccapp-providers\.json/i, /TOOLS\.md/i]) {
    assert.doesNotMatch(devInst, forbidden, `developer_instructions must not contain ${forbidden}`);
  }

  // 生成 config.toml 并严格校验 TOML 合法性与字段边界
  const toml = buildSafeConfigToml({
    cwd: testWs,
    trusted: true,
    developerInstructions: devInst,
  });
  assert.doesNotMatch(toml, /^base_instructions\s*=/m, "绝不覆盖 base_instructions");
  assert.doesNotMatch(toml, /^model_instructions_file\s*=/m, "绝不覆盖 model_instructions_file");
  const parsedVal = parseTopLevelTomlKey(toml, "developer_instructions");
  assert.equal(parsedVal, devInst.trim(), "TOML 解码值必须与原始 developer_instructions 完全一致");

  // 验证经 codex-pool.mjs 落盘到分片 config.toml，且不写 AGENTS.md
  const pool = createCodexPool({
    shardsBaseDir: path.join(tmpRoot, "shards"),
    clientFactory: () => ({ pid: 999999, isAlive: () => true, initialize: async () => ({}), close: () => {} }),
  });
  const shard = await pool.acquireShard({
    trustDomain: "trusted:inst",
    providerKey: "codex-chatgpt",
    authIdentity: "oauth",
    cwd: testWs,
    trusted: true,
    developerInstructions: devInst,
    skipNetTunnel: true,
  });
  const shardToml = fs.readFileSync(path.join(shard.dirs.codexHome, "config.toml"), "utf8");
  assert.equal(parseTopLevelTomlKey(shardToml, "developer_instructions"), devInst.trim());
  assert.equal(fs.existsSync(path.join(shard.dirs.codexHome, "AGENTS.md")), false);
  pool.closeAll({ immediate: true });
});

test("3. integrity.mjs 与 tamper.mjs 按引擎动态切换 OpenAI/Codnexture 与 Anthropic/HachiNeo", () => {
  bindEnginePorts(null);
  bindEnginePorts(CODEX_ENGINE_PORTS);
  assert.match(spoofNote(), /OpenAI/);
  assert.doesNotMatch(spoofNote(), /Anthropic/);
  assert.match(integrityNote("edited"), /changed outside Codnexture/);
  tamperAck();
  tamperNote();
  tamperRecord("app", ["codex"]);
  const cxTamper = tamperNote(null, "codex");
  assert.match(cxTamper, /App note: Codnexture detected/);
  assert.doesNotMatch(cxTamper, /HachiNeo/);

  bindEnginePorts(null);
  bindEnginePorts(AGY_ENGINE_PORTS);
  assert.match(spoofNote(), /Anthropic/);
  assert.match(integrityNote("edited"), /changed outside HachiNeo/);
  tamperAck();
  tamperNote();
  tamperRecord("app", ["TOOLS.md"]);
  assert.match(tamperNote(null, "agy"), /App note: HachiNeo detected/);
});

const REAL_CODEX_BIN = "/data/user/0/ha.chi.neo/files/usr/tmp/codex-poc/ci-artifact/codex-aarch64-unknown-linux-musl";
const REAL_STATIC_RUN = fileURLToPath(new URL("../../android/nativelib/libccstaticrun.so", import.meta.url));
const CAN_RUN_REAL_CODEX = (process.platform === "linux" || process.platform === "android") && process.arch === "arm64"
  && fs.existsSync(REAL_CODEX_BIN) && fs.existsSync(REAL_STATIC_RUN) && fs.existsSync("/system/bin/linker64");

test("4. 真机 codex-app-server 0.178.0 实测：加载 developer_instructions 不报错且 model/list 返回官方最新模型", { skip: !CAN_RUN_REAL_CODEX }, async () => {
  const prevVia = process.env.CCAPP_STATIC_RUN_VIA_LINKER;
  process.env.CCAPP_STATIC_RUN_VIA_LINKER = "1";
  const realHome = path.join(tmpRoot, "real-codex-home");
  const realSqlite = path.join(tmpRoot, "real-codex-sqlite");
  fs.mkdirSync(realHome, { recursive: true });
  fs.mkdirSync(realSqlite, { recursive: true });

  const devInst = buildCodexAndroidDeveloperInstructions({ cwd: testWs, workspace: testWs, sharedDir: "/sdcard/hachineo" });
  const toml = buildSafeConfigToml({ cwd: testWs, trusted: true, developerInstructions: devInst });
  fs.writeFileSync(path.join(realHome, "config.toml"), toml, { mode: 0o600 });

  const client = createCodexClient({
    codexBin: REAL_CODEX_BIN,
    staticRun: REAL_STATIC_RUN,
    viaLinker: true,
    cwd: testWs,
    codexHome: realHome,
    codexSqliteHome: realSqlite,
  });
  try {
    await client.initialize();
    const list = await fetchCodexOfficialModels({
      providerId: "codex-chatgpt",
      accountId: "real-probe",
      force: true,
      client,
      codexHome: realHome,
      allowColdStart: false,
    });
    assert.ok(Array.isArray(list) && list.length >= 5, `expected live official models from codex 0.178.0, got ${list?.length}`);
    assert.ok(list.some((m) => /^gpt-6/i.test(m.id)), "codex 0.178.0 should return GPT-6.x models");
    assert.ok(list.every((m) => Array.isArray(m.effort?.supported_levels) && m.effort.supported_levels.length > 0));
    assert.equal(isKnownOfficialCodexModel(list[0].id), true);
  } finally {
    client.close({ immediate: true });
    if (prevVia === undefined) delete process.env.CCAPP_STATIC_RUN_VIA_LINKER;
    else process.env.CCAPP_STATIC_RUN_VIA_LINKER = prevVia;
  }
});
