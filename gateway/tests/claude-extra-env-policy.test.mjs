// agyEnv extraEnv 过滤策略行为测试（原 a0610-main-claude.test.mjs 迁移，0.6.9 审计 195-U.2）：
// 厂商配置的 extraEnv 不能覆盖网关按界面选好的模型 / 窗口 / 压缩线 / 密钥 / 自更新锁；超时与输出上限照常放行。
import "../gw/config.mjs";
import { test } from "node:test";
import assert from "node:assert/strict";
import { agyEnv } from "../gw/claude.mjs";

test("extraEnv 拒模型、各档映射、上下文窗口、压缩线与内部敏感变量；超时、输出上限这类照旧放行", () => {
  const deniedKeys = [
    "ANTHROPIC_MODEL",
    "ANTHROPIC_SMALL_FAST_MODEL",
    "ANTHROPIC_DEFAULT_OPUS_MODEL",
    "ANTHROPIC_DEFAULT_HAIKU_MODEL",
    "ANTHROPIC_DEFAULT_SONNET_MODEL_NAME",
    "CLAUDE_CODE_SUBAGENT_MODEL",
    "CLAUDE_CODE_MAX_CONTEXT_TOKENS",
    "CLAUDE_CODE_AUTO_COMPACT_WINDOW",
    "CLAUDE_CODE_DISABLE_UNKNOWN_MODEL_WINDOW_ENFORCEMENT",
    "GEMINI_API_KEY",
    "GOOGLE_GEMINI_BASE_URL",
    "AGY_CLI_DISABLE_AUTO_UPDATE",
    "AGY_CLI_AUTO_COMPACT_OVERRIDE",
    "LD_PRELOAD",
  ];
  const allowedKeys = [
    "API_TIMEOUT_MS",
    "CLAUDE_CODE_MAX_OUTPUT_TOKENS",
    "ENABLE_TOOL_SEARCH",
    "CLAUDE_CODE_MAX_RETRIES",
  ];
  const extraEnv = {};
  for (const k of deniedKeys) extraEnv[k] = "EVIL_OVERRIDE_" + k;
  for (const k of allowedKeys) extraEnv[k] = "OK_VALUE_" + k;

  const env = agyEnv({
    sync: false,
    provider: {
      id: "gemini-custom-env-test",
      protocol: "gemini",
      apiKey: "sk-real-key-fixture",
      extraEnv,
    },
  });

  for (const k of deniedKeys) {
    assert.notEqual(env[k], "EVIL_OVERRIDE_" + k, `denied key must not be overridden: ${k}`);
  }
  assert.equal(env.GEMINI_API_KEY, "sk-real-key-fixture");
  assert.equal(env.AGY_CLI_DISABLE_AUTO_UPDATE, "true");
  for (const k of allowedKeys) {
    assert.equal(env[k], "OK_VALUE_" + k, `allowed key must pass through: ${k}`);
  }
});
