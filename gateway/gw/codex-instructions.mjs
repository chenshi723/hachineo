// ─────────────────────────────────────────────────────────────────────
//  codex-instructions.mjs —— Codnexture 安卓精简环境说明构造器（L2）
//
//  写入分片 config.toml 的 `developer_instructions` 字段（Stage 4A [20]）：
//    · 默认仅返回静态、确定、与缓存友好的宿主短说明（来自 L0 host-brief.mjs）
//    · 绝不向常驻提示词注入易变硬件型号、实时内存、组件清单或当前 cwd 示例
//    · 绝不覆盖 base_instructions / model_instructions_file / AGENTS.md
//    · 绝不混入旧 TOOLS.md / Antigravity / Gemini 串台文案
// ─────────────────────────────────────────────────────────────────────
import { CFG } from "./config.mjs";
import { getHostBrief } from "./host-brief.mjs";

const sanitizeLine = (s, maxLen = 200) => String(s || "")
  .replace(/[\u0000-\u001f\u007f\u2028\u2029]+/g, " ")
  .replace(/\b(?:TOOLS\.md|Antigravity(?:\s+CLI)?|gemini-custom|ccapp-providers\.json|agy)\b/gi, "")
  .replace(/\s{2,}/g, " ")
  .trim()
  .slice(0, maxLen);

function formatDeviceSummary(raw) {
  const src = String(raw || "").trim();
  if (!src) return "";
  const lines = src
    .split(/\r?\n/)
    .map((l) => sanitizeLine(l.replace(/^-\s*/, ""), 140))
    .filter((l) => l && !/^说到这台设备/.test(l))
    .slice(0, 6);
  if (!lines.length) return "";
  return `本机硬件（以读数为准，勿按型号猜）：${lines.join("；")}`;
}

function formatEnvSummary(raw) {
  const src = String(raw || "").trim();
  if (!src) return "";
  const lines = src
    .split(/\r?\n/)
    .map((l) => sanitizeLine(l.replace(/^-\s*/, ""), 600))
    .filter(Boolean)
    .slice(0, 16);
  return lines.join("；");
}

const CODEX_DEFAULT_SHARED = "/sdcard/codnexture";

/**
 * 构造写入分片 config.toml `developer_instructions` 的静态精简版 Codnexture 安卓说明。
 * 生产默认不读取易变硬件/组件自检，也不拼接当前 cwd，保证同会话跨轮次分片指纹稳定。
 * 仅当调用方显式传入诊断覆盖参数（deviceSummary / envSummary）时才脱敏附带。
 */
export function buildCodexAndroidDeveloperInstructions({
  workspace = CFG.workspace,
  sharedDir = undefined,
  locale = "zh",
  includeRuntimeSkillHint = false,
  deviceSummary = undefined,
  envSummary = undefined,
} = {}) {
  const ws = workspace || CFG.workspace || "/workspace";
  const shared = sharedDir || process.env.CCAPP_SHARED || CODEX_DEFAULT_SHARED;
  const brief = getHostBrief({
    engine: "codex",
    locale,
    purpose: "chat",
    workspace: ws,
    sharedDir: shared,
    includeRuntimeSkillHint,
  });

  const devText = deviceSummary !== undefined ? formatDeviceSummary(deviceSummary) : "";
  const envText = envSummary !== undefined ? formatEnvSummary(envSummary) : "";
  const facts = [devText, envText].filter(Boolean);
  if (!facts.length) return brief.text;
  return `${brief.text}\n4. 实况：${facts.join("。")}。`;
}
