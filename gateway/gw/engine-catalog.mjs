// ─────────────────────────────────────────────────────────────────────
//  engine-catalog.mjs —— 双引擎静态目录与本地元数据探测（L1，零跨引擎出边）
//
//  供 providers.mjs / models.mjs / caps.mjs / ext-cli.mjs 在 APP_ENGINE="codex"
//  时切换为原生 Codex 厂商、模型、斜杠命令、工具与技能/MCP 清单，严守规则 #5 隔离墙。
//  TOML 词法与单写者委托给 L0 toml-codec.mjs 与 L1 extension-store.mjs。
// ─────────────────────────────────────────────────────────────────────
import crypto from "node:crypto";
import fs from "node:fs";
import path from "node:path";
import {
  countTomlBracketDelta,
  matchTomlSectionHeader,
  parseCodexMcpFromToml,
  parseCodexSkillOverridesFromToml,
  parseMcpSectionHeader,
  readTomlStrict,
  splitTomlSections,
  stripManagedTomlLines,
  stripTomlComment,
  tomlKey,
  tomlStr,
} from "./toml-codec.mjs";
import { mutateCodexMcpToml, mutateCodexSkillOverrideToml } from "./extension-store.mjs";

export {
  countTomlBracketDelta,
  matchTomlSectionHeader,
  parseCodexMcpFromToml,
  parseMcpSectionHeader,
  readTomlStrict as readCodexTomlStrict,
  splitTomlSections,
  stripManagedTomlLines,
  stripTomlComment,
  tomlKey,
  tomlStr,
};

/** 判定当前运行态是否为 Codex 引擎（优先已绑定引擎名，顶层初始化期回落环境变量） */
export function isCodexRuntime(boundEngineName = null) {
  if (boundEngineName) return boundEngineName === "codex";
  return String(process.env.APP_ENGINE || process.env.CCAPP_ENGINE || "agy").trim().toLowerCase() === "codex";
}

export const defaultProviderId = (boundEngineName = null) => engineProfile(boundEngineName).defaultProviderId;

function resolveCodexHome(homeDir, codexHomeOverride = "") {
  const h = String(homeDir || process.env.CCAPP_HOME || process.env.HOME || "");
  const explicit = String(codexHomeOverride || "").trim();
  return { h, codexHome: explicit ? path.resolve(explicit) : (process.env.CODEX_HOME || (h ? path.join(h, ".codex") : "")) };
}

export function codexSkillsDir(homeDir) {
  const { codexHome } = resolveCodexHome(homeDir);
  return codexHome ? path.join(codexHome, "skills") : "";
}

export const CODEX_EFFORT_LEVELS = Object.freeze(["low", "medium", "high", "xhigh", "max"]);
export const DYNAMIC_CODEX_CUSTOM_ID_RE = /^codex-custom-[a-z0-9][a-z0-9_-]{0,31}$/;
export const MAX_DYNAMIC_CODEX_CUSTOM = 32;
export const isDynamicCodexCustomId = (id) => typeof id === "string" && DYNAMIC_CODEX_CUSTOM_ID_RE.test(id);
export const isCodexCustomId = (id) => id === "codex-custom" || isDynamicCodexCustomId(id);
export function sanitizeProviderLabel(raw) {
  if (typeof raw !== "string") return "";
  return raw.replace(/[\x00-\x1f\x7f]+/g, " ").replace(/\s+/g, " ").trim().slice(0, 60);
}

const mkFallbackModel = (id, name, context_window = 272000, max_output_tokens = 128000, levels = ["low", "medium", "high", "xhigh"]) => ({
  id, name, context_window, max_output_tokens, input_modalities: ["text", "image"],
  effort: { supported_levels: [...levels], default_level: "medium" },
});

export const CODEX_FALLBACK_MODELS = Object.freeze([
  mkFallbackModel("gpt-5.4", "GPT-5.4"), mkFallbackModel("gpt-5.3-codex", "GPT-5.3 Codex"),
  mkFallbackModel("gpt-5.2-codex", "GPT-5.2 Codex"), mkFallbackModel("gpt-5.1-codex-max", "GPT-5.1 Codex Max"),
  mkFallbackModel("gpt-5.1-codex-mini", "GPT-5.1 Codex Mini", 272000, 128000, ["low", "medium", "high"]),
  mkFallbackModel("o3", "o3", 200000, 100000, ["low", "medium", "high"]),
  mkFallbackModel("o4-mini", "o4-mini", 200000, 100000, ["low", "medium", "high"]),
]);

export const CODEX_PRESETS = Object.freeze({
  "codex-chatgpt": {
    label: "ChatGPT 账户登录 (Codex)", labelEn: "ChatGPT sign-in (Codex)", group: "codex", login: true, explicit: true,
    nativeModels: true, inlineImages: true, authType: "chatgpt", baseUrl: "https://chatgpt.com/backend-api/codex",
    authStyle: "oauth", defaultModel: null, fallbackModels: CODEX_FALLBACK_MODELS,
    hint: "使用个人 ChatGPT 账户（Plus / Pro / Team / Enterprise）经浏览器 OAuth 或设备码登录官方 Codex CLI。",
    hintEn: "Sign in with your ChatGPT account (Plus / Pro / Team / Enterprise) via browser OAuth or device code through official Codex CLI.",
  },
  "codex-openai": {
    label: "OpenAI API Key", labelEn: "OpenAI API Key", group: "codex", nativeModels: true, inlineImages: true,
    authType: "openai-api-key", authStyle: "bearer", modelsAuth: "bearer", wireApi: "responses",
    baseUrl: "https://api.openai.com/v1", modelsUrl: "https://api.openai.com/v1/models",
    keyUrl: "https://platform.openai.com/api-keys", defaultModel: "gpt-5.4", fastModel: "gpt-5.1-codex-mini",
    fallbackModels: CODEX_FALLBACK_MODELS,
    hint: "使用 OpenAI Platform API Key（Responses API），凭据以 0600 权限保存在本机 ~/.codex/api-providers.json（并同步至 ccapp-providers.json）。",
    hintEn: "Uses an OpenAI Platform API key (Responses API), stored locally in ~/.codex/api-providers.json (and synced with ccapp-providers.json) with mode 0600.",
  },
  "codex-custom": {
    label: "自定义接口 (Responses / Chat)", labelEn: "Custom API Endpoint (Responses / Chat)", group: "codex", custom: true,
    nativeModels: false, inlineImages: true, authType: "openai-api-key", authStyle: "bearer", modelsAuth: "bearer",
    protocol: "codex-relay", wireApi: "chat_completions", baseUrl: "", modelsUrl: "",
    defaultModel: "gpt-5.4", fastModel: "", fallbackModels: [],
    hint: "支持任意 OpenAI 兼容服务（如 DeepSeek、通义或自建网关，兼容 Responses / Chat 协议）。",
    hintEn: "Supports any OpenAI-compatible service (e.g. DeepSeek, Qwen, or self-hosted gateways; compatible with Responses / Chat protocols).",
  },
});

export const CODEX_COMMAND_META = Object.freeze({
  clear:       { cat: "会话",   desc: "清空当前对话记录并重置上下文", local: true },
  new:         { cat: "会话",   desc: "保留当前对话，另开一个新对话", local: true },
  rename:      { cat: "会话",   desc: "重命名当前会话（用法：/rename 新标题）", local: true },
  model:       { cat: "配置",   desc: "查看或切换 Codex 模型", local: true },
  effort:      { cat: "配置",   desc: "调整推理力度（low / medium / high / xhigh / max）", local: true },
  autocompact: { cat: "上下文", desc: "查看或设置自动压缩提醒线", local: true },
  login:       { cat: "配置",   desc: "登录 ChatGPT / Codex 账户", local: true },
  compact:     { cat: "上下文", desc: "压缩对话历史，释放上下文空间", local: false },
  plan:        { cat: "工作流", desc: "进入 Plan Mode 先规划再修改代码", local: false },
  diff:        { cat: "工作流", desc: "查看当前工作区代码改动对比", local: false },
  review:      { cat: "工作流", desc: "对当前改动发起 Codex 代码审查", local: false },
  undo:        { cat: "会话",   desc: "撤回最近一轮对话（不改动工作区文件）", local: false },
  status:      { cat: "配置",   desc: "查看当前 Codex 会话与模型状态", local: false },
  mcp:         { cat: "工作流", desc: "查看已配置的 MCP 服务器列表", local: false },
  skills:      { cat: "工作流", desc: "查看当前可用的 .agents/skills 技能", local: false },
  init:        { cat: "工作流", desc: "在当前项目生成 AGENTS.md 指南", local: false },
});

export const CODEX_BUILTIN_TOOLS = Object.freeze(["shell_command", "apply_patch", "read_file", "view_image", "web_search", "update_plan", "request_user_input", "spawn_agent"]);
export const CODEX_BUILTIN_AGENTS = Object.freeze(["default", "explorer", "worker"]);

export const AGY_FALLBACK_MODELS = Object.freeze([
  { id: "gemini-4-neon", name: "Gemini 4 Neon", context_window: 0, input_modalities: ["text", "image"], effort: { supported_levels: ["low", "medium", "high", "xhigh"], default_level: "high" } },
  { id: "gemini-4-carbon", name: "Gemini 4 Carbon", context_window: 0, input_modalities: ["text", "image"], effort: { supported_levels: ["low", "medium", "high"], default_level: "high" } },
  { id: "gemini-4-argon", name: "Gemini 4 Argon", context_window: 0, input_modalities: ["text", "image"], effort: { supported_levels: ["low", "medium", "high"], default_level: "high" } },
  { id: "gemini-4-hydrogen", name: "Gemini 4 Hydrogen", context_window: 0, input_modalities: ["text", "image"], effort: { supported_levels: ["low", "medium", "high", "xhigh"], default_level: "high" } },
  { id: "gemini-pro-orchestrator-neon", name: "Orchestrator (Neon)", context_window: 0, input_modalities: ["text", "image"] },
  { id: "gemini-3.8-flash", name: "Gemini 3.8 Flash", context_window: 0, input_modalities: ["text", "image"], effort: { supported_levels: ["low", "medium", "high"], default_level: "high" } },
  { id: "claude-opus-5-5", name: "Claude Opus 5.5", context_window: 0, input_modalities: ["text", "image"], effort: { supported_levels: ["low", "medium", "high"], default_level: "high" } },
  { id: "claude-sonnet-5-5", name: "Claude Sonnet 5.5", context_window: 0, input_modalities: ["text", "image"], effort: { supported_levels: ["low", "medium", "high"], default_level: "high" } },
  { id: "gpt-oss-120b-medium", name: "GPT-OSS 120B (Medium)", context_window: 0, input_modalities: ["text", "image"] },
]);

export const AGY_COMMAND_META = Object.freeze({
  clear:       { cat: "会话",   desc: "清空当前对话记录并重置上下文", local: true },
  new:         { cat: "会话",   desc: "保留当前对话，另开一个新对话", local: true },
  rename:      { cat: "会话",   desc: "重命名当前会话（用法：/rename 新标题）", local: true },
  model:       { cat: "配置",   desc: "查看或切换模型", local: true },
  effort:      { cat: "配置",   desc: "调整思考强度（low / medium / high / xhigh）", local: true },
  autocompact: { cat: "上下文", desc: "查看或设置自动压缩提醒线", local: true },
  login:       { cat: "配置",   desc: "登录 Google Antigravity 账户", local: true },
  compact:     { cat: "上下文", desc: "压缩对话历史，释放上下文空间", local: false },
  goal:        { cat: "工作流", desc: "持续自主执行直到目标完全达成", local: false },
  plan:        { cat: "工作流", desc: "先仔细规划再动手执行", local: false },
  schedule:    { cat: "工作流", desc: "设定定时任务或一次性提醒", local: false },
  "grill-me":  { cat: "工作流", desc: "通过交互访谈对齐方案与设计细节", local: false },
  teamwork:    { cat: "工作流", desc: "派出多代理团队协作完成大型任务", local: false },
  learn:       { cat: "工作流", desc: "总结经验并沉淀为可复用技能或规则", local: false },
  boost:       { cat: "工作流", desc: "启用 Boost 多代理编排深度思考与验证", local: false },
  btw:         { cat: "会话",   desc: "发起不打断当前任务的旁路提问", local: false },
  fork:        { cat: "会话",   desc: "从当前对话分支出新会话", local: false },
  rewind:      { cat: "会话",   desc: "回退对话历史与文件状态到指定节点", local: false },
  context:     { cat: "上下文", desc: "查看当前上下文窗口占用明细", local: false },
  usage:       { cat: "配置",   desc: "查看当前账户额度与用量统计", local: false },
  diff:        { cat: "工作流", desc: "查看当前工作区代码改动对比", local: false },
  theme:       { cat: "配置",   desc: "切换终端界面配色主题", local: false },
});

export const AGY_BUILTIN_TOOLS = Object.freeze([
  "read_file", "edit_file", "write_file", "run_command", "manage_task",
  "search_web", "ask_question", "schedule",
  "define_subagent", "invoke_subagent", "manage_subagents", "send_message", "run_workflow",
]);
export const AGY_BUILTIN_AGENTS = Object.freeze(["self", "research", "image-generator"]);

function deepFreeze(v, seen = new WeakSet()) {
  if (!v || typeof v !== "object" || seen.has(v)) return v;
  seen.add(v);
  if (!(v instanceof RegExp)) {
    for (const key of Object.keys(v)) deepFreeze(v[key], seen);
  }
  return Object.isFrozen(v) ? v : Object.freeze(v);
}

const ENGINE_PROFILE_CODEX = deepFreeze({
  engine: "codex",
  capsEngine: "codex",
  isCodex: true,
  appName: "Codnexture",
  appPackages: ["codnexture", "ha.chi.codnexture"],
  cliLabel: "Codex CLI",
  cliShortLabel: "Codex CLI",
  vendorLabel: "OpenAI",
  termsVendorLabel: "OpenAI / ChatGPT",
  stateDirName: ".codnexture",
  sharedDirName: "codnexture",
  sharedDirDefault: "/sdcard/codnexture",
  issueRepoUrl: "https://github.com/chenshi723/codnexture/issues/new",
  defaultProviderId: "codex-chatgpt",
  defaultFallbackModel: "codex",
  builtinProvider: { id: "codex-chatgpt", ...CODEX_PRESETS["codex-chatgpt"], explicit: true },
  commandMeta: CODEX_COMMAND_META,
  builtinCommands: Object.keys(CODEX_COMMAND_META),
  builtinTools: CODEX_BUILTIN_TOOLS,
  builtinAgents: CODEX_BUILTIN_AGENTS,
  slashNoKeyRe: /^\/(model|models|effort|autocompact|compact|undo|plan|diff|review|mcp|skills|status|init)\b/i,
  supportsRemoteSlashInject: false,
  supportsFullEffortAliases: false,
  projectInstrSpecs: [
    { targetId: "agents", kind: "agents", scope: "project", name: "AGENTS.md", editable: true, isDefault: true },
    { targetId: "agents_override", kind: "agents_override", scope: "project", name: "AGENTS.override.md", editable: false, isDefault: false },
  ],
  projectInitCheckNames: ["AGENTS.md"],
  supportInstrOverrideRead: true,
  projectDocFiles: ["AGENTS.override.md", "AGENTS.md"],
  cmdScopeSubdir: ".codex",
  userCmdSubdir: "prompts",
  hasSecondaryCmdDir: true,
  skillRootsTemplate: {
    primaryRel: ".codex/skills",
    primarySource: "codex",
    displayPath: "~/.codex/skills",
    extraSpecs: [
      { rel: ".agents/skills", source: "agents", toggleable: true },
      { rel: ".codex/skills/.system", source: "system", requireMeta: true, underPrimary: true },
    ],
  },
  tasksSubdir: "tasks",
  supportsPlugins: false,
  hasCcVerified: false,
  hasQuotaRefresh: false,
  hasLegacyClaudeSettingsAutoCompact: false,
  hasLegacyFileHistory: false,
  supportsHostBriefSystemAppend: false,
  syncSettingsOnRun: false,
  installScriptName: "install-codex.mjs",
  reconcileUninstalledMarkers: [".codex-uninstalled", ".agy-uninstalled"],
  sessionPackBrand: "Codnexture",
});

const ENGINE_PROFILE_AGY = deepFreeze({
  engine: "agy",
  capsEngine: "antigravity",
  isCodex: false,
  appName: "HachiNeo",
  appPackages: ["hachineo", "ha.chi.neo"],
  cliLabel: "Antigravity CLI (agy)",
  cliShortLabel: "Antigravity CLI",
  vendorLabel: "Anthropic",
  termsVendorLabel: "Google Antigravity",
  stateDirName: ".hachineo",
  sharedDirName: "hachineo",
  sharedDirDefault: "/sdcard/hachineo",
  issueRepoUrl: "https://github.com/chenshi723/hachineo/issues/new",
  defaultProviderId: "antigravity",
  defaultFallbackModel: "antigravity",
  builtinProvider: {
    id: "antigravity", label: "Google Antigravity 订阅登录", labelEn: "Google Antigravity sign-in",
    group: "antigravity", login: true, explicit: true, nativeModels: true, inlineImages: true,
    authType: "oauth-personal", baseUrl: "https://antigravity.google", authStyle: "oauth",
    defaultModel: null, fallbackModels: AGY_FALLBACK_MODELS,
  },
  commandMeta: AGY_COMMAND_META,
  builtinCommands: Object.keys(AGY_COMMAND_META),
  builtinTools: AGY_BUILTIN_TOOLS,
  builtinAgents: AGY_BUILTIN_AGENTS,
  slashNoKeyRe: /^\/(model|models|effort|autocompact)\b/i,
  supportsRemoteSlashInject: true,
  supportsFullEffortAliases: true,
  projectInstrSpecs: [
    { targetId: "gemini", kind: "gemini", scope: "project", name: "GEMINI.md", editable: true, isDefault: true },
    { targetId: "agents", kind: "agents", scope: "project", name: "AGENTS.md", editable: true, isDefault: false },
    { targetId: "claude_legacy", kind: "claude_legacy", scope: "project", name: "CLAUDE.md", editable: false, isDefault: false },
  ],
  projectInitCheckNames: ["GEMINI.md", "AGENTS.md", "CLAUDE.md"],
  supportInstrOverrideRead: false,
  projectDocFiles: [],
  cmdScopeSubdir: ".claude",
  userCmdSubdir: "commands",
  hasSecondaryCmdDir: false,
  skillRootsTemplate: {
    primaryRel: ".gemini/config/skills",
    primarySource: "gemini",
    displayPath: "~/.gemini/config/skills",
    extraSpecs: [
      { rel: ".gemini/antigravity-cli/skills", source: "antigravity" },
      { rel: ".agents/skills", source: "agents" },
      { rel: ".claude/skills", source: "claude-legacy" },
    ],
  },
  tasksSubdir: "tasks",
  supportsPlugins: true,
  hasCcVerified: true,
  hasQuotaRefresh: true,
  hasLegacyClaudeSettingsAutoCompact: true,
  hasLegacyFileHistory: true,
  supportsHostBriefSystemAppend: true,
  syncSettingsOnRun: true,
  installScriptName: "install-agy.mjs",
  reconcileUninstalledMarkers: [".agy-uninstalled", ".claude-uninstalled"],
  sessionPackBrand: "HachiNeo",
});

/** 返回指定（或当前运行态）引擎的只读静态元数据描述对象（Codex vs AGY） */
export function engineProfile(engineName = null) {
  return isCodexRuntime(engineName) ? ENGINE_PROFILE_CODEX : ENGINE_PROFILE_AGY;
}

const CODEX_META_SEAL_CACHE = new Map();
const CODEX_SHA256_RE = /^[0-9a-f]{64}$/i;

function verifyCodexLocalSeal(binPath, expectedSha) {
  let fd = null;
  try {
    const lst = fs.lstatSync(binPath, { bigint: true });
    if (lst.isSymbolicLink() || !lst.isFile() || lst.size < 64n) return { ok: false, reason: "missing_or_invalid_binary" };
    const stKey = `${lst.dev}:${lst.ino}:${lst.size}:${lst.mtimeNs}:${lst.ctimeNs}`, exp = expectedSha ? expectedSha.toLowerCase() : "";
    const cached = CODEX_META_SEAL_CACHE.get(binPath);
    if (cached && cached.stKey === stKey && cached.exp === exp) return cached.res;
    fd = fs.openSync(binPath, fs.constants.O_RDONLY | (fs.constants.O_NOFOLLOW || 0));
    const fst = fs.fstatSync(fd, { bigint: true });
    if (!fst.isFile() || fst.dev !== lst.dev || fst.ino !== lst.ino || fst.size < 64n) return { ok: false, reason: "missing_or_invalid_binary" };
    const buf = Buffer.allocUnsafe(65536), n0 = fs.readSync(fd, buf, 0, buf.length, 0);
    if (n0 < 20 || buf[0] !== 0x7f || buf[1] !== 0x45 || buf[2] !== 0x4c || buf[3] !== 0x46 || buf[4] !== 2 || buf[5] !== 1 || buf.readUInt16LE(18) !== 183) return { ok: false, reason: "invalid_elf_header" };
    if (!exp) return { ok: false, reason: "missing_install_seal" };
    const h = crypto.createHash("sha256");
    h.update(buf.subarray(0, n0));
    for (let pos = n0, n; (n = fs.readSync(fd, buf, 0, buf.length, pos)) > 0; pos += n) h.update(buf.subarray(0, n));
    const a = Buffer.from(h.digest("hex"), "utf8"), b = Buffer.from(exp, "utf8");
    const res = a.length === b.length && crypto.timingSafeEqual(a, b) ? { ok: true, reason: "" } : { ok: false, reason: "sha256_mismatch" };
    CODEX_META_SEAL_CACHE.set(binPath, { stKey, exp, res });
    return res;
  } catch { /* 二进制缺失或校验 I/O 异常 */ return { ok: false, reason: "missing_or_invalid_binary" }; } finally {
    if (fd !== null) { try { fs.closeSync(fd); } catch { /* 关闭只读封签句柄忽略异常 */ } }
  }
}

/** 读取本机 Codex 安装元数据版本号、安装封签校验结果与二进制就绪态（有 current.path 时即使设了 CCAPP_CODEX_BIN 也以 current.path 为唯一权威，坏指针 fail-closed） */
export function readCodexLocalMeta(homeDir) {
  const h = String(homeDir || process.env.CCAPP_HOME || process.env.HOME || "");
  const envBin = process.env.CCAPP_CODEX_BIN || process.env.CCAPP_CODEX || "";
  let binPath = "";
  let version = "", expectedSha = "", corruptPointer = false, hasPtr = false;
  if (h) {
    const base = path.join(h, ".codnexture");
    const ptrFile = path.join(base, "current.path");
    try {
      const pst = fs.lstatSync(ptrFile);
      hasPtr = true;
      if (pst.isSymbolicLink() || !pst.isFile() || pst.size > 128) {
        corruptPointer = true;
      } else {
        const raw = fs.readFileSync(ptrFile, "utf8").replace(/\r?\n$/, "");
        if (!/^[0-9a-f]{64}$/.test(raw)) {
          corruptPointer = true;
        } else {
          const genDir = path.join(base, "versions", raw);
          binPath = path.join(genDir, "bin", "codex");
          try {
            const r = JSON.parse(fs.readFileSync(path.join(genDir, "receipt.json"), "utf8"));
            version = String(r?.codexVersion || r?.version || r?.tag || "").trim().replace(/^codex-cli\s+/i, "").replace(/^rust-v/i, "");
            const sha = String(r?.sha256Bin || "").trim().toLowerCase();
            if (CODEX_SHA256_RE.test(sha)) expectedSha = sha;
          } catch { /* 缺收据时在后续封签环节 fail-closed */ }
        }
      }
    } catch { /* 无分代指针时兼容回退显式覆写或旧扁平布局 */ }
    if (!hasPtr) {
      binPath = envBin || path.join(base, "bin", "codex");
      if (!envBin || path.resolve(envBin) === path.resolve(path.join(base, "bin", "codex"))) {
        try {
          const j = JSON.parse(fs.readFileSync(path.join(base, "codex-install.json"), "utf8"));
          version = String(j?.codexVersion || j?.version || j?.tag || "").trim().replace(/^codex-cli\s+/i, "").replace(/^rust-v/i, "");
          const sha = String(j?.sha256Bin || "").trim().toLowerCase();
          if (CODEX_SHA256_RE.test(sha)) expectedSha = sha;
        } catch { /* 未落盘安装记录时留空 */ }
      }
    }
  } else {
    binPath = envBin;
  }
  if (corruptPointer) {
    return { ready: false, binPath: "", version: "", sealed: false, sealReason: "corrupt_current_pointer", tampered: true };
  }
  let exists = false, isSymlink = false, regularSizeOk = false;
  if (binPath) {
    try { const st = fs.lstatSync(binPath); exists = true; isSymlink = st.isSymbolicLink(); regularSizeOk = !isSymlink && st.isFile() && st.size >= 64; }
    catch { /* 二进制尚未安装 */ }
  }
  const seal = binPath ? verifyCodexLocalSeal(binPath, expectedSha) : { ok: false, reason: "missing_or_invalid_binary" };
  const sealed = seal.ok, sealReason = seal.reason || "";
  return { ready: sealed || (!expectedSha && process.env.CCAPP_TEST === "1" && regularSizeOk), binPath, version, sealed, sealReason, tampered: exists && (isSymlink || (Boolean(expectedSha) && !sealed)) };
}

/** 仅当跨包前缀无法通过 ELF DT_RUNPATH 等长重定位（10B 同长或 11..18B 短链）时，才需全局 LD_LIBRARY_PATH=$PREFIX/lib 兜底 */
export function needsCrossPkgLdLibraryPath(prefix) {
  const p = String(prefix || "").replace(/\/+$/, "");
  if (!p) return false;
  const m = /(?:^|\/)([a-z][a-z0-9_]*(?:\.[a-z0-9_]+)+)\/files\/usr$/i.exec(p);
  if (!m) return !/\/ha\.chi\.neo\/files\/usr$/i.test(p);
  const pkg = m[1];
  if (pkg === "ha.chi.neo") return false;
  if (/[^\x20-\x7e]|[/\\]/.test(pkg)) return true;
  const bytes = Buffer.byteLength(pkg, "utf8");
  return bytes < 10 || bytes > 18;
}

/** 跨包复用 devkit 时补齐全套 $PREFIX 工具链环境变量（避免硬编码 /data/data/ha.chi.neo/files/usr 失效） */
export function applyCrossPkgToolEnv(env, prefix) {
  if (!env || typeof env !== "object" || !prefix) return env;
  const p = String(prefix).replace(/\/+$/, ""), pkgMatch = /(?:^|\/)([a-z][a-z0-9_]*(?:\.[a-z0-9_]+)+)\/files\/usr$/i.exec(p);
  const filesDir = path.dirname(p);
  const dataRootMatch = /^(\/data\/(?:data|user\/\d+|user_de\/\d+)\/([^/]+))(?:\/|$)/.exec(p);
  const ownPkg = pkgMatch ? pkgMatch[1] : (dataRootMatch?.[2] || "");
  const dataDir = filesDir && filesDir !== p
    ? (path.basename(filesDir) === "files" ? path.dirname(filesDir) : (dataRootMatch && (!ownPkg || dataRootMatch[2] === ownPkg) ? dataRootMatch[1] : ""))
    : "";
  if (dataDir && dataDir !== filesDir && fs.existsSync(dataDir)) {
    const legacyDir = ownPkg ? `/data/data/${ownPkg}` : dataDir;
    const primaryDir = ownPkg && dataDir === legacyDir ? `/data/user/0/${ownPkg}` : dataDir;
    env.TERMUX_APP__DATA_DIR ||= primaryDir;
    env.TERMUX_APP__LEGACY_DATA_DIR ||= legacyDir;
  }
  if (pkgMatch && pkgMatch[1] !== "ha.chi.neo") {
    const libDir = path.join(p, "lib");
    if (fs.existsSync(libDir)) {
      if (needsCrossPkgLdLibraryPath(p)) env.LD_LIBRARY_PATH ||= libDir;
      env.TERMUX__PREFIX ||= p; env.TERMUX__ROOTFS ||= path.dirname(p);
    }
    env.GIT_CONFIG_NOSYSTEM ||= "1";
  }
  const ca = path.join(p, "etc", "tls", "cert.pem");
  if (fs.existsSync(ca)) for (const k of ["SSL_CERT_FILE", "CURL_CA_BUNDLE", "REQUESTS_CA_BUNDLE", "GIT_SSL_CAINFO", "NODE_EXTRA_CA_CERTS"]) env[k] ||= ca;
  for (const [key, segs] of [
    ["OPENSSL_CONF", ["etc", "tls", "openssl.cnf"]], ["SSL_CERT_DIR", ["etc", "tls", "certs"]],
    ["GIT_EXEC_PATH", ["libexec", "git-core"]], ["GIT_TEMPLATE_DIR", ["share", "git-core", "templates"]],
    ["FONTCONFIG_FILE", ["etc", "fonts", "fonts.conf"]], ["MAGICK_CONFIGURE_PATH", ["etc", "ImageMagick-7"]],
    ["MAGIC", ["share", "misc", "magic.mgc"]], ["AWKPATH", ["share", "awk"]], ["AWKLIBPATH", ["lib", "gawk"]],
  ]) { const full = path.join(p, ...segs); if (!env[key] && fs.existsSync(full)) env[key] = full; }
  if (!env.OPENSSL_MODULES) {
    const childOssl = String(process.env.CCAPP_CHILD_OPENSSL_MODULES || "").trim(), osslMod = childOssl || path.join(p, "lib", "ossl-modules");
    if (childOssl || fs.existsSync(osslMod)) env.OPENSSL_MODULES = osslMod;
  }
  if (!env.npm_config_nodedir && fs.existsSync(p)) env.npm_config_nodedir = p;
  const ti = path.join(p, "share", "terminfo");
  if (fs.existsSync(ti)) { env.TERMINFO ||= ti; env.TERMINFO_DIRS ||= ti; }
  return env;
}

/** 扫描 Codex 本地技能（~/.agents/skills、~/.codex/skills）与 MCP 配置（~/.codex/config.toml） */
export function scanCodexLocal(homeDir) {
  const { h, codexHome } = resolveCodexHome(homeDir), skills = new Set();
  const readDirs = (d) => {
    if (!d) return;
    try {
      for (const ent of fs.readdirSync(d, { withFileTypes: true })) {
        if (ent.name.startsWith(".")) continue;
        if (ent.isDirectory()) skills.add(ent.name);
        else if (ent.isSymbolicLink()) { try { if (fs.statSync(path.join(d, ent.name)).isDirectory()) skills.add(ent.name); } catch { /* 忽略失效符号链接 */ } }
      }
    } catch { /* 技能目录不存在时跳过 */ }
  };
  if (h) readDirs(path.join(h, ".agents", "skills"));
  if (codexHome) readDirs(path.join(codexHome, "skills"));
  let mcp = [];
  if (codexHome) {
    try {
      mcp = parseCodexMcpFromToml(fs.readFileSync(path.join(codexHome, "config.toml"), "utf8"))
        .filter((s) => s.url || s.command)
        .map((s) => ({ name: s.name, status: s.enabled ? "configured" : "disabled", transport: s.url ? "http" : "stdio", ...(s.url ? { url: s.url } : {}) }));
    } catch { /* 未配置 config.toml 时 MCP 为空 */ }
  }
  return { skills: [...skills].sort(), plugins: [], mcp };
}

function decodeJwtBrief(token) {
  if (typeof token !== "string") return null;
  const parts = token.split(".");
  if (parts.length < 2 || !parts[1]) return null;
  try { return JSON.parse(Buffer.from(parts[1], "base64url").toString("utf8")); } catch { /* 非标准 JWT 忽略 */ return null; }
}

/** 轻量只读检查 $CODEX_HOME/auth.json 凭据摘要（仅认可真实 ChatGPT OAuth 令牌，绝不把空文件或纯 API Key 误判为已登录） */
export function readCodexAuthBrief(homeDir) {
  const { codexHome } = resolveCodexHome(homeDir);
  if (!codexHome) return { loggedIn: false, authMethod: "none", hasApiKey: false, email: null, plan: null };
  try {
    const j = JSON.parse(fs.readFileSync(path.join(codexHome, "auth.json"), "utf8"));
    const tok = j && typeof j.tokens === "object" ? j.tokens : null;
    const rawType = typeof j?.type === "string" ? j.type.trim().toLowerCase() : "";
    const hasOAuth = !(rawType !== "" && rawType !== "chatgpt") && !!(tok && (tok.access_token || tok.id_token || tok.refresh_token));
    const hasKey = !!(j && (j.OPENAI_API_KEY || j.api_key));
    if (!hasOAuth) return { loggedIn: false, authMethod: hasKey ? "openai-api-key" : "none", hasApiKey: hasKey, email: null, plan: null };
    const jwt = decodeJwtBrief(tok.id_token) || decodeJwtBrief(tok.access_token);
    const authClaim = jwt && typeof jwt["https://api.openai.com/auth"] === "object" ? jwt["https://api.openai.com/auth"] : null;
    return {
      loggedIn: true, authMethod: "chatgpt", hasApiKey: hasKey,
      email: String(tok.email || j.email || jwt?.email || "").trim() || null,
      plan: String(tok.plan_type || j.plan || authClaim?.chatgpt_plan_type || "").trim() || null,
    };
  } catch { /* 尚未登录或 auth.json 不可读 */ return { loggedIn: false, authMethod: "none", hasApiKey: false, email: null, plan: null }; }
}

/** 向 $CODEX_HOME/config.toml 无损增/改/删/启/停 [mcp_servers.<name>]（走统一 extension-store 单写者） */
export function writeCodexMcpToml(homeDir, op, spec, opts = null) {
  const explicitCodexHome = typeof opts === "string" ? opts : (opts?.codexHome || "");
  const { codexHome } = resolveCodexHome(homeDir, explicitCodexHome);
  return mutateCodexMcpToml(codexHome, op, spec, {
    rejectDuplicate: Boolean(opts && typeof opts === "object" && opts.rejectDuplicate),
    expectedRevision: opts && typeof opts === "object" ? opts.expectedRevision : undefined,
    markUserConf: !(opts && typeof opts === "object" && opts.markUserConf === false),
    updateTombstone: !(opts && typeof opts === "object" && opts.updateTombstone === false),
  });
}

/** 读取 $CODEX_HOME/config.toml 中 [[skills.config]] 全部覆盖明细（含 name 与 path 级禁用） */
export function readCodexSkillOverrideDetails(homeDir, codexHomeOverride = "") {
  const { codexHome } = resolveCodexHome(homeDir, codexHomeOverride);
  if (!codexHome) return { byName: {}, byPath: {}, entries: [] };
  try {
    return parseCodexSkillOverridesFromToml(fs.readFileSync(path.join(codexHome, "config.toml"), "utf8"));
  } catch { /* 无 config.toml 返回空表 */ return { byName: {}, byPath: {}, entries: [] }; }
}

/** 读取 $CODEX_HOME/config.toml 中 [[skills.config]] 按名称索引的技能启停覆盖（返回 { [name]: boolean }） */
export function readCodexSkillOverrides(homeDir, codexHomeOverride = "") {
  return readCodexSkillOverrideDetails(homeDir, codexHomeOverride).byName;
}

/** 向 $CODEX_HOME/config.toml 写入/清除 [[skills.config]] 技能启停覆盖（支持 name 或 { name, path }） */
export function writeCodexSkillOverride(homeDir, nameOrTarget, enabled, opts = null) {
  const explicitCodexHome = typeof opts === "string" ? opts : (opts?.codexHome || "");
  const { codexHome } = resolveCodexHome(homeDir, explicitCodexHome);
  return mutateCodexSkillOverrideToml(codexHome, nameOrTarget, enabled, {
    expectedRevision: opts && typeof opts === "object" ? opts.expectedRevision : undefined,
    requireExpectedRevision: Boolean(opts && typeof opts === "object" && opts.requireExpectedRevision === true),
    markUserConf: !(opts && typeof opts === "object" && opts.markUserConf === false),
  });
}

const CATALOG_EFFORT_LEVELS = Object.freeze([["low", "Low"], ["medium", "Medium"], ["high", "High"], ["xhigh", "Extra high"], ["max", "Maximum"]].map(([effort, d]) => Object.freeze({ effort, description: `${d} reasoning` })));
const CATALOG_BASE_INSTRUCTIONS = "You are Codex, an AI coding assistant running in a local workspace. Be concise, accurate, and use the provided tools carefully.";

/** 构造对齐 codex 0.178.0 ModelInfo 必填字段的自定义模型目录（含 apply_patch freeform 与全档位推理力度） */
export function buildCustomModelCatalog(slugs, { contextWindow = 200_000, defaultEffort = "medium", windowsBySlug = null, defaultDeepSeekWindow = 128_000, baseInstructions = "" } = {}) {
  const list = Array.isArray(slugs) ? slugs : [slugs], seen = new Set(), models = [];
  const normDef = ["low", "medium", "high", "xhigh", "max"].includes(String(defaultEffort || "").trim().toLowerCase()) ? String(defaultEffort).trim().toLowerCase() : "medium";
  const dsWin = Number.isFinite(Number(defaultDeepSeekWindow)) && Number(defaultDeepSeekWindow) > 0 ? Number(defaultDeepSeekWindow) : 0;
  const resolvedBaseInst = typeof baseInstructions === "string" && baseInstructions.trim() ? baseInstructions : CATALOG_BASE_INSTRUCTIONS;
  for (const raw of list) {
    const slug = String(raw || "").trim();
    if (!slug || seen.has(slug)) continue;
    seen.add(slug);
    const isDeepSeek = /(?:^|\/)(?:deepseek|ds-)/i.test(slug);
    const customWin = windowsBySlug && typeof windowsBySlug === "object" ? Number(windowsBySlug[slug]) : 0;
    const fallbackWin = Number(contextWindow) || 200_000;
    const resolvedWin = Number.isFinite(customWin) && customWin > 0 ? customWin : (isDeepSeek && dsWin > 0 && fallbackWin === 200_000 ? dsWin : fallbackWin);
    models.push({
      slug, display_name: slug, description: `Custom Codnexture model ${slug}`,
      default_reasoning_level: normDef, supported_reasoning_levels: CATALOG_EFFORT_LEVELS.map((x) => ({ ...x })),
      shell_type: "shell_command", tool_mode: "direct", visibility: "list", supported_in_api: true, priority: 1,
      support_verbosity: false, experimental_supported_tools: [], base_instructions: resolvedBaseInst,
      supports_reasoning_summaries: true, default_reasoning_summary: "auto", supports_parallel_tool_calls: true,
      prefer_websockets: false, input_modalities: isDeepSeek ? ["text"] : ["text", "image"],
      truncation_policy: { mode: "tokens", limit: 10000 }, effective_context_window_percent: 95,
      context_window: Math.max(8192, resolvedWin), apply_patch_tool_type: "freeform",
    });
  }
  return { models };
}
