// ─────────────────────────────────────────────────────────────────────
//  userconf-paths.mjs —— 用户级配置纳管路径清单与分类规则（L1）
//
//  覆盖 Claude Code / Antigravity CLI / Codex（~/.codex、~/.agents、~/.codnexture）
//  所有会被对话自动加载或触发执行的配置文件与目录；排除运行态临时目录与标记防误报。
// ─────────────────────────────────────────────────────────────────────
import fs from "node:fs";
import { SAFE_KEYS } from "./projtrust.mjs";

// 单个文件；JSON 的几个只看会让东西跑起来的那部分（claude / agy 自己常写的统计、提示次数之类不算）
export const UC_FILES = [
  ".claude/CLAUDE.md", ".claude/settings.json", ".claude/settings.local.json", ".claude.json",
  ".claude/plugins/installed_plugins.json", ".claude/plugins/known_marketplaces.json",
  ".gemini/GEMINI.md",
  ".gemini/config/mcp_config.json", ".gemini/config/config.json", ".gemini/config/hooks.json",
  ".gemini/config/skills.json", ".gemini/config/plugins.json",
  ".gemini/antigravity-cli/GEMINI.md", ".gemini/antigravity-cli/CLAUDE.md",
  ".gemini/antigravity-cli/settings.json", ".gemini/antigravity-cli/settings.local.json",
  ".codex/config.toml", ".codex/hooks.json", ".codex/AGENTS.md", ".codex/AGENTS.override.md",
];

// 整个目录：规则、输出风格、skill、子代理、斜杠命令、钩子脚本、插件本体、Codex 规则/技能/提示词与 ~/.codnexture
// 注：~/.gemini/antigravity-cli/ 刻意排除 brain/log/cache/bin/builtin/凭据；~/.codnexture/ 排除运行态 shards 分片目录
export const UC_TREES = [
  ".claude/rules", ".claude/output-styles", ".claude/skills", ".claude/agents", ".claude/commands", ".claude/hooks",
  ".claude/plugins/cache", ".claude/plugins/marketplaces", ".claude/plugins/repos",
  ".gemini/config/plugins", ".gemini/config/skills", ".gemini/config/rules", ".gemini/config/agents",
  ".gemini/antigravity-cli/rules", ".gemini/antigravity-cli/skills", ".gemini/antigravity-cli/agents",
  ".gemini/antigravity-cli/commands", ".gemini/antigravity-cli/hooks", ".gemini/antigravity-cli/plugins",
  ".codex/rules", ".codex/skills", ".codex/prompts", ".codex/commands", ".agents/skills", ".codnexture",
];

// 仅放本身不在 UC_TREES 中的父目录，避免 watchOne 非递归与递归监视同目录冲突
export const UC_PARENTS = [
  "", ".claude", ".claude/plugins", ".gemini", ".gemini/config", ".gemini/antigravity-cli",
  ".codex", ".agents",
];

// 发行版只问这些关键配置项：MCP / 权限 / 钩子 / 插件配置 / Codex 配置
export const UC_SEALED = [
  ".claude.json",
  ".claude/settings.json",
  ".gemini/config/mcp_config.json",
  ".gemini/config/config.json",
  ".gemini/config/hooks.json",
  ".gemini/config/skills.json",
  ".gemini/config/plugins.json",
  ".gemini/antigravity-cli/settings.json",
  ".gemini/antigravity-cli/settings.local.json",
  ".codex/config.toml",
  ".codex/hooks.json",
];

/** 运行态易变目录与应用自管安装子路径/工具快照（绝不整体排除 .codnexture，真实非受管文件仍受监护） */
export function isVolatileTreeRel(rel) {
  return rel === ".codnexture/shards" || rel.startsWith(".codnexture/shards/")
    || rel === ".codnexture/cache" || rel.startsWith(".codnexture/cache/")
    || rel === ".codnexture/bin" || rel.startsWith(".codnexture/bin/")
    || rel === ".codnexture/versions" || rel.startsWith(".codnexture/versions/")
    || rel === ".codnexture/staging" || rel.startsWith(".codnexture/staging/")
    || rel === ".codnexture/dl-cache" || rel.startsWith(".codnexture/dl-cache/")
    || rel === ".codnexture/state" || rel.startsWith(".codnexture/state/")
    || rel === ".codnexture/current.path"
    || /^\.codnexture\/\.current\.path\.tmp-[^/]+$/.test(rel)
    || rel === ".codnexture/codex-install.json"
    || rel === ".codnexture/tool-snapshot.json"
    || /^\.codnexture\/\.(?:tool-snapshot|codex-install)\.json\.tmp-[^/]+$/.test(rel)
    || /^\.codnexture\/(?:tool-snapshot|codex-install)\.json\.bad-[^/]+$/.test(rel);
}

export const isJsonPart = (rel) =>
  rel === ".claude.json"
  || rel === ".gemini/config/mcp_config.json"
  || /\/settings(\.local)?\.json$/.test(rel);

/** JSON 里要管的那一块：设置文件去掉不让东西跑起来的键；.claude.json 与 .gemini/config/mcp_config.json 只看 MCP 服务器 */
export function riskyPart(rel, j) {
  if (!j || typeof j !== "object" || Array.isArray(j)) return null;
  if (rel === ".claude.json") {
    const out = {};
    if (j.mcpServers && Object.keys(j.mcpServers).length) out.mcpServers = j.mcpServers;
    const pr = {};
    for (const [k, v] of Object.entries(j.projects || {})) {
      if (v && v.mcpServers && Object.keys(v.mcpServers).length) pr[k] = v.mcpServers;
    }
    if (Object.keys(pr).length) out.projects = pr;
    return out;
  }
  if (rel === ".gemini/config/mcp_config.json") {
    const out = {};
    if (j.mcpServers && Object.keys(j.mcpServers).length) out.mcpServers = j.mcpServers;
    return out;
  }
  if (rel.endsWith("/settings.json") || rel.endsWith("/settings.local.json")) {
    const out = {};
    for (const [k, v] of Object.entries(j)) if (!SAFE_KEYS.has(k)) out[k] = v;
    return out;
  }
  return null;
}

// Claude Code 自己在插件版本目录根上记的运行状态：.in_use/<pid>、.orphaned_at
export const UC_MARKER = /^\.claude\/plugins\/cache\/[^/]+\/[^/]+\/[^/]+\/(?:\.in_use\/[0-9]{1,10}|\.orphaned_at)$/;
const MARKER_MAX = 4096;
export function isRuntimeMarker(rel, abs) {
  if (!UC_MARKER.test(rel)) return false;
  try {
    const l = fs.lstatSync(abs);
    return l.isFile() && l.size <= MARKER_MAX;
  } catch { /* 读取运行标记属性失败按普通文件处理 */ return false; }
}

// 第一次检查（升级上来、还没有记录）：直接进每次对话或会自己运行的先给用户看一眼；其余（skill、命令…）直接认下
export const isStrongUserConf = (rel) =>
  rel === ".claude/CLAUDE.md"
  || rel.startsWith(".claude/rules/")
  || rel.startsWith(".claude/output-styles/")
  || rel.startsWith(".claude/plugins/")
  || rel === ".gemini/GEMINI.md"
  || rel === ".gemini/config/config.json"
  || rel === ".gemini/config/hooks.json"
  || rel === ".gemini/config/skills.json"
  || rel === ".gemini/config/plugins.json"
  || rel.startsWith(".gemini/config/plugins/")
  || rel.startsWith(".gemini/config/rules/")
  || rel === ".gemini/antigravity-cli/GEMINI.md"
  || rel === ".gemini/antigravity-cli/CLAUDE.md"
  || rel.startsWith(".gemini/antigravity-cli/rules/")
  || rel.startsWith(".gemini/antigravity-cli/hooks/")
  || rel.startsWith(".gemini/antigravity-cli/plugins/")
  || rel === ".codex/config.toml"
  || rel === ".codex/hooks.json"
  || rel === ".codex/AGENTS.md"
  || rel === ".codex/AGENTS.override.md"
  || rel.startsWith(".codex/rules/")
  || rel.startsWith(".codnexture/")
  || isJsonPart(rel);

export function revertNoteSubject(rels) {
  const list = (rels || []).filter((r) => typeof r === "string" && !r.startsWith("…"));
  const isCodexRel = (r) => r.startsWith(".codex/") || r.startsWith(".codnexture/") || r.startsWith(".agents/");
  const isGeminiRel = (r) => r.startsWith(".gemini/");
  const isClaudeRel = (r) => r === ".claude.json" || r.startsWith(".claude/");
  if (list.length && list.every(isCodexRel)) return "Codex configuration";
  if (list.length && list.every(isGeminiRel)) return "Antigravity CLI configuration";
  if (list.length && list.every(isClaudeRel)) return "Claude Code configuration";
  return "assistant configuration";
}
