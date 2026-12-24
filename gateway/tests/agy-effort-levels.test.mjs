import "../gw/config.mjs";
import { test } from "node:test";
import assert from "node:assert/strict";
import { parseAgyModelsOutput, effortLevelsOf, normEffort } from "../gw/models.mjs";
import { resolveEffortAlias } from "../gw/modelcmd.mjs";

test("parseAgyModelsOutput 归并 none 与 max 档位并按从低到高排序", () => {
  const raw = [
    "gemini-4-neon-max       Gemini 4 Neon (Max)",
    "gemini-4-neon-none      Gemini 4 Neon (None)",
    "gemini-4-neon-high      Gemini 4 Neon (High)",
    "gemini-4-neon-low       Gemini 4 Neon (Low)",
    "gemini-4-neon-xhigh     Gemini 4 Neon (XHigh)",
    "gemini-4-neon-medium    Gemini 4 Neon (Medium)",
    "gemini-4-carbon-low     Gemini 4 Carbon (Low)",
    "gemini-4-carbon-high    Gemini 4 Carbon (High)",
    "gpt-oss-120b-max        GPT OSS 120B (Max)",
  ].join("\n");

  const list = parseAgyModelsOutput(raw);
  const neon = list.find((m) => m.id === "gemini-4-neon");
  const carbon = list.find((m) => m.id === "gemini-4-carbon");
  const oss = list.find((m) => m.id === "gpt-oss-120b-max");

  assert.deepEqual(neon.effort.supported_levels, ["none", "low", "medium", "high", "xhigh", "max"]);
  assert.equal(neon.effort.default_level, "high");
  assert.deepEqual(carbon.effort.supported_levels, ["low", "high"]);
  assert.deepEqual(oss.effort.supported_levels, ["max"]);

  const p = { group: "antigravity" };
  assert.deepEqual(effortLevelsOf(neon, p), ["none", "low", "medium", "high", "xhigh", "max"]);
  assert.equal(normEffort(neon, "none", p), "none");
  assert.equal(normEffort(neon, "max", p), "max");
  // 不支持 none / max 的模型不会被硬凑，回落到模型默认档
  assert.equal(normEffort(carbon, "none", p), "high");
  assert.equal(normEffort(carbon, "max", p), "high");
});

test("resolveEffortAlias 按模型真实档位动态映射 highest / lowest / normal / xhigh", () => {
  // 仅支持 low/high 的 AGY 模型：highest / xhigh 映射到 high，不再硬编码不存在的 max
  assert.equal(resolveEffortAlias("highest", ["low", "high"], false), "high");
  assert.equal(resolveEffortAlias("xhigh", ["low", "high"], false), "high");
  assert.equal(resolveEffortAlias("lowest", ["low", "high"], false), "low");
  assert.equal(resolveEffortAlias("normal", ["low", "high"], false), "high");

  // 支持 none..max 的 AGY 模型：lowest 映射到 none，normal 映射到 medium，highest 映射到 max
  const full = ["none", "low", "medium", "high", "xhigh", "max"];
  assert.equal(resolveEffortAlias("lowest", full, false), "none");
  assert.equal(resolveEffortAlias("normal", full, false), "medium");
  assert.equal(resolveEffortAlias("highest", full, false), "max");

  // 最高档为 xhigh（无 max）的 AGY 模型：highest 映射到 xhigh
  assert.equal(resolveEffortAlias("highest", ["low", "medium", "high", "xhigh"], false), "xhigh");

  // Codex 模型保持 highest->xhigh、lowest->low、normal->medium
  assert.equal(resolveEffortAlias("highest", ["low", "medium", "high", "xhigh"], true), "xhigh");
  assert.equal(resolveEffortAlias("lowest", ["low", "medium", "high", "xhigh"], true), "low");
  assert.equal(resolveEffortAlias("normal", ["low", "medium", "high", "xhigh"], true), "medium");
});
