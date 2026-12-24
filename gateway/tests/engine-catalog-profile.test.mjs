// engine-catalog-profile.test.mjs —— 验证 engineProfile("agy" | "codex") 冻结、字段完整与双引擎一致性
import { test } from "node:test";
import assert from "node:assert/strict";
import fs from "node:fs";
import os from "node:os";
import path from "node:path";
import { spawnSync } from "node:child_process";
import { fileURLToPath, pathToFileURL } from "node:url";

import {
  AGY_BUILTIN_AGENTS,
  AGY_BUILTIN_TOOLS,
  AGY_COMMAND_META,
  AGY_FALLBACK_MODELS,
  CODEX_BUILTIN_AGENTS,
  CODEX_BUILTIN_TOOLS,
  CODEX_COMMAND_META,
  defaultProviderId,
  engineProfile,
} from "../gw/engine-catalog.mjs";
import { resolveSkillRoots } from "../gw/skill-meta.mjs";
import { resolveProjectInstructions } from "../gw/project-instr.mjs";

const HERE = path.dirname(fileURLToPath(import.meta.url));
const CATALOG_URL = pathToFileURL(path.resolve(HERE, "..", "gw", "engine-catalog.mjs")).href;

function assertDeepFrozen(val, trail = "root") {
  if (!val || typeof val !== "object") return;
  assert.equal(Object.isFrozen(val), true, `${trail} 必须已冻结`);
  if (val instanceof RegExp) return;
  for (const key of Object.keys(val)) {
    assertDeepFrozen(val[key], `${trail}.${key}`);
  }
}

test("engineProfile(\"agy\") 与 engineProfile(\"codex\") 字段完整且深度冻结", () => {
  const agy = engineProfile("agy");
  const codex = engineProfile("codex");
  const antigravity = engineProfile("antigravity");

  assert.strictEqual(antigravity, agy, "\"antigravity\" 应映射到 AGY profile");
  assert.notStrictEqual(agy, codex);

  assert.deepEqual(Object.keys(agy).sort(), Object.keys(codex).sort(), "双引擎 profile 键集必须完全一致");
  assertDeepFrozen(agy, "agy");
  assertDeepFrozen(codex, "codex");

  assert.throws(() => { agy.appName = "tampered"; }, TypeError);
  assert.throws(() => { codex.builtinCommands.push("x"); }, TypeError);
  assert.throws(() => { codex.commandMeta.clear.local = false; }, TypeError);
  assert.throws(() => { agy.skillRootsTemplate.extraSpecs.push({}); }, TypeError);
  assert.throws(() => { agy.builtinProvider.fallbackModels.push({}); }, TypeError);
});

test("engineProfile 双引擎身份、命令、工具、指令与技能元数据一致性", () => {
  const agy = engineProfile("agy");
  const codex = engineProfile("codex");

  // 1. 引擎与产品标识
  assert.equal(agy.engine, "agy");
  assert.equal(agy.capsEngine, "antigravity");
  assert.equal(agy.isCodex, false);
  assert.equal(agy.appName, "HachiNeo");
  assert.deepEqual(agy.appPackages, ["hachineo", "ha.chi.neo"]);
  assert.equal(agy.stateDirName, ".hachineo");
  assert.equal(agy.sharedDirName, "hachineo");
  assert.equal(agy.sharedDirDefault, "/sdcard/hachineo");
  assert.equal(agy.defaultProviderId, "antigravity");
  assert.equal(agy.defaultFallbackModel, "antigravity");
  assert.equal(agy.builtinProvider.id, "antigravity");
  assert.equal(agy.builtinProvider.fallbackModels, AGY_FALLBACK_MODELS);
  assert.equal(agy.installScriptName, "install-agy.mjs");
  assert.equal(agy.sessionPackBrand, "HachiNeo");
  assert.equal(defaultProviderId("agy"), agy.defaultProviderId);

  assert.equal(codex.engine, "codex");
  assert.equal(codex.capsEngine, "codex");
  assert.equal(codex.isCodex, true);
  assert.equal(codex.appName, "Codnexture");
  assert.deepEqual(codex.appPackages, ["codnexture", "ha.chi.codnexture"]);
  assert.equal(codex.stateDirName, ".codnexture");
  assert.equal(codex.sharedDirName, "codnexture");
  assert.equal(codex.sharedDirDefault, "/sdcard/codnexture");
  assert.equal(codex.defaultProviderId, "codex-chatgpt");
  assert.equal(codex.defaultFallbackModel, "codex");
  assert.equal(codex.builtinProvider.id, "codex-chatgpt");
  assert.equal(codex.installScriptName, "install-codex.mjs");
  assert.equal(codex.sessionPackBrand, "Codnexture");
  assert.equal(defaultProviderId("codex"), codex.defaultProviderId);

  // 2. 命令、工具、代理与斜杠正则
  assert.strictEqual(agy.commandMeta, AGY_COMMAND_META);
  assert.strictEqual(codex.commandMeta, CODEX_COMMAND_META);
  assert.deepEqual(agy.builtinCommands, Object.keys(AGY_COMMAND_META));
  assert.deepEqual(codex.builtinCommands, Object.keys(CODEX_COMMAND_META));
  assert.strictEqual(agy.builtinTools, AGY_BUILTIN_TOOLS);
  assert.strictEqual(codex.builtinTools, CODEX_BUILTIN_TOOLS);
  assert.strictEqual(agy.builtinAgents, AGY_BUILTIN_AGENTS);
  assert.strictEqual(codex.builtinAgents, CODEX_BUILTIN_AGENTS);
  assert.equal(agy.slashNoKeyRe.test("/compact"), false);
  assert.equal(agy.slashNoKeyRe.test("/model"), true);
  assert.equal(codex.slashNoKeyRe.test("/compact"), true);
  assert.equal(codex.slashNoKeyRe.test("/plan"), true);

  // 3. 项目指令与命令目录
  assert.equal(agy.cmdScopeSubdir, ".claude");
  assert.equal(agy.userCmdSubdir, "commands");
  assert.equal(agy.hasSecondaryCmdDir, false);
  assert.equal(codex.cmdScopeSubdir, ".codex");
  assert.equal(codex.userCmdSubdir, "prompts");
  assert.equal(codex.hasSecondaryCmdDir, true);

  const agyDefInstr = agy.projectInstrSpecs.filter((s) => s.isDefault);
  const codexDefInstr = codex.projectInstrSpecs.filter((s) => s.isDefault);
  assert.equal(agyDefInstr.length, 1);
  assert.equal(agyDefInstr[0].name, "GEMINI.md");
  assert.equal(agyDefInstr[0].editable, true);
  assert.ok(agy.projectInitCheckNames.includes(agyDefInstr[0].name));
  assert.equal(codexDefInstr.length, 1);
  assert.equal(codexDefInstr[0].name, "AGENTS.md");
  assert.equal(codexDefInstr[0].editable, true);
  assert.ok(codex.projectInitCheckNames.includes(codexDefInstr[0].name));
  assert.equal(agy.supportInstrOverrideRead, false);
  assert.equal(codex.supportInstrOverrideRead, true);

  // 4. 策略与开关标志
  assert.equal(agy.supportsPlugins, true);
  assert.equal(codex.supportsPlugins, false);
  assert.equal(agy.hasCcVerified, true);
  assert.equal(codex.hasCcVerified, false);
  assert.equal(agy.hasQuotaRefresh, true);
  assert.equal(codex.hasQuotaRefresh, false);
  assert.equal(agy.supportsHostBriefSystemAppend, true);
  assert.equal(codex.supportsHostBriefSystemAppend, false);
  assert.equal(agy.syncSettingsOnRun, true);
  assert.equal(codex.syncSettingsOnRun, false);

  // 5. 与下游解析 helper 对齐
  const fakeHome = "/tmp/fake-home-profile";
  const agySkills = resolveSkillRoots("agy", fakeHome);
  const codexSkills = resolveSkillRoots("codex", fakeHome);
  assert.equal(agySkills.primaryRel, agy.skillRootsTemplate.primaryRel);
  assert.equal(agySkills.displayPath, agy.skillRootsTemplate.displayPath);
  assert.equal(codexSkills.primaryRel, codex.skillRootsTemplate.primaryRel);
  assert.equal(codexSkills.displayPath, codex.skillRootsTemplate.displayPath);

  const agyInstr = resolveProjectInstructions({ engine: "agy" });
  const codexInstr = resolveProjectInstructions({ engine: "codex" });
  assert.equal(agyInstr.defaultFileName, "GEMINI.md");
  assert.equal(codexInstr.defaultFileName, "AGENTS.md");
});

test("engineProfile(null) 在未绑定态回落环境变量 APP_ENGINE / CCAPP_ENGINE", () => {
  const tmp = fs.mkdtempSync(path.join(os.tmpdir(), "engine-profile-env-"));
  try {
    for (const [appEngine, expected] of [["agy", "agy"], ["codex", "codex"]]) {
      const r = spawnSync(
        process.execPath,
        [
          "--input-type=module",
          "-e",
          `const { engineProfile } = await import(${JSON.stringify(CATALOG_URL)}); const p = engineProfile(); console.log(JSON.stringify({ engine: p.engine, appName: p.appName, isCodex: p.isCodex }));`,
        ],
        {
          cwd: tmp,
          env: { ...process.env, APP_ENGINE: appEngine, CCAPP_ENGINE: appEngine },
          encoding: "utf8",
          timeout: 15_000,
        },
      );
      assert.ifError(r.error);
      assert.equal(r.status, 0, r.stderr || r.stdout);
      const parsed = JSON.parse(r.stdout.trim());
      assert.equal(parsed.engine, expected);
      assert.equal(parsed.isCodex, expected === "codex");
      assert.equal(parsed.appName, expected === "codex" ? "Codnexture" : "HachiNeo");
    }
  } finally {
    fs.rmSync(tmp, { recursive: true, force: true });
  }
});
