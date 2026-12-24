// ─────────────────────────────────────────────────────────────────────
//  model-capabilities.mjs —— 统一模型能力归一化、推理力度解析与渠道路由判定（L0 零内部出边）
//
//  职责：
//    · 推理力度解析（精确匹配优先于排名降级，支持自定义档位与 ultra/max/none/minimal）
//    · Codex `model/list` 条目归一化（保留 input_modalities/audio/serviceTier/multiAgentVersion/upgrade 等能力字段）
//    · 官方 OpenAI API Key 直连与中转站分流判定（不把官方 api.openai.com 误路由进 codex-relay）
//    · 真值上下文窗口与自动压缩线分离、账号标识脱敏与旧工件兼容目录能力门禁
// ─────────────────────────────────────────────────────────────────────
import crypto from "node:crypto";

export const SAFE_EFFORT_RE = /^[a-z0-9_-]{1,32}$/;
export const EFFORT_RANK = Object.freeze({
  none: -1,
  minimal: 0,
  low: 1,
  medium: 2,
  high: 3,
  xhigh: 4,
  max: 5,
  ultra: 6,
  persistent: 7,
});
const SAFE_MODALITIES = new Set(["text", "image", "audio", "video", "pdf", "document", "file"]);

/** 归一化推理力度档位标识（兼容对象包装与 extra_high / extra-high 别名） */
export function normalizeEffortToken(raw) {
  const s = typeof raw === "string"
    ? raw
    : (raw && typeof raw === "object"
      ? (raw.reasoningEffort ?? raw.reasoning_effort ?? raw.effort ?? raw.id ?? "")
      : "");
  const norm = String(s || "").trim().toLowerCase();
  if (!norm) return "";
  if (norm === "extra_high" || norm === "extra-high") return "xhigh";
  return SAFE_EFFORT_RE.test(norm) ? norm : "";
}

/**
 * 推理力度解析（精确匹配优先于排名降级）：
 *   1. 支持列表为空或直接命中精确档位（含模型自定义档位如 custom-level）→ 原样返回，不降级
 *   2. 未命中时若偏好档位属于已知等级 → 向下寻找最近受支持的已知等级
 *   3. 无更低已知等级或未知自定义偏好 → 回退至模型默认档位或首个支持档位
 */
export function resolveReasoningEffort(preferred, supportedEfforts = [], defaultEffort = "medium") {
  const pref = normalizeEffortToken(preferred);
  const def = normalizeEffortToken(defaultEffort) || "medium";
  const list = [];
  if (Array.isArray(supportedEfforts)) {
    for (const raw of supportedEfforts) {
      const tok = normalizeEffortToken(raw);
      if (tok && !list.includes(tok)) list.push(tok);
    }
  }
  if (!pref) {
    const eff = list.length ? (list.includes(def) ? def : list[0]) : def;
    return { effective: eff, preferred: pref, downgraded: false };
  }
  if (!list.length || list.includes(pref)) {
    return { effective: pref, preferred: pref, downgraded: false };
  }
  if (Object.hasOwn(EFFORT_RANK, pref)) {
    const pRank = EFFORT_RANK[pref];
    const lower = list
      .filter((x) => Object.hasOwn(EFFORT_RANK, x) && EFFORT_RANK[x] < pRank)
      .sort((a, b) => EFFORT_RANK[b] - EFFORT_RANK[a]);
    if (lower.length) return { effective: lower[0], preferred: pref, downgraded: true };
  }
  const fallback = list.includes(def) ? def : list[0];
  return { effective: fallback, preferred: pref, downgraded: true };
}

/** 归一化 Codex `model/list` 响应条目（保留多模态、多档推理力度与扩展能力元数据） */
export function normalizeCodexModelList(rawInput) {
  const arr = Array.isArray(rawInput)
    ? rawInput
    : (Array.isArray(rawInput?.data) ? rawInput.data : (Array.isArray(rawInput?.models) ? rawInput.models : []));
  const out = [];
  const seen = new Set();
  for (const item of arr) {
    if (!item || typeof item !== "object") continue;
    const vis = String(item.visibility || "").trim().toLowerCase();
    if (item.hidden === true || item.isHidden === true || vis === "hide" || vis === "none") continue;
    const id = String(item.id || item.slug || item.model || "").trim().slice(0, 200);
    if (!id || seen.has(id)) continue;
    seen.add(id);

    const name = String(item.displayName || item.display_name || item.name || id).trim().slice(0, 200) || id;
    const rawEfforts = item.supportedReasoningEfforts
      ?? item.supported_reasoning_efforts
      ?? item.supportedReasoningLevels
      ?? item.supported_reasoning_levels
      ?? item.effort?.supported_levels;
    const levels = [];
    if (Array.isArray(rawEfforts)) {
      for (const e of rawEfforts) {
        const tok = normalizeEffortToken(e);
        if (tok && !levels.includes(tok)) levels.push(tok);
      }
    }
    const defTok = normalizeEffortToken(
      item.defaultReasoningEffort
      ?? item.default_reasoning_effort
      ?? item.defaultReasoningLevel
      ?? item.default_reasoning_level
      ?? item.effort?.default_level,
    );
    const effort = levels.length
      ? { supported_levels: levels, default_level: (defTok && levels.includes(defTok)) ? defTok : (levels.includes("medium") ? "medium" : levels[0]) }
      : (defTok ? { supported_levels: [defTok], default_level: defTok } : null);

    const rawMods = item.inputModalities ?? item.input_modalities;
    const mods = Array.isArray(rawMods)
      ? rawMods.map((x) => String(x || "").trim().toLowerCase()).filter((x) => SAFE_MODALITIES.has(x))
      : [];
    const inputModalities = mods.length ? [...new Set(mods)] : ["text", "image"];

    const cw = Number(item.contextWindow ?? item.context_window ?? item.context_length ?? item.max_model_len ?? item.max_allowed_size ?? item.maxInputTokens ?? item.max_input_tokens ?? 0);
    const maxOut = Number(item.maxOutputTokens ?? item.max_output_tokens ?? item.maxTokens ?? item.max_tokens ?? 0);
    const isDefault = Boolean(item.isDefault ?? item.is_default);
    const serviceTier = String(item.serviceTier ?? item.service_tier ?? "").trim();
    const multiAgentVersion = item.multiAgentVersion ?? item.multi_agent_version ?? null;
    const upgrade = item.upgrade ?? item.upgradeInfo ?? item.upgrade_info ?? null;
    const supportsReasoningSummaries = item.supportsReasoningSummaries ?? item.supports_reasoning_summaries;

    out.push({
      id,
      name,
      context_window: Number.isFinite(cw) && cw > 0 ? Math.round(cw) : 0,
      max_output_tokens: Number.isFinite(maxOut) && maxOut > 0 ? Math.round(maxOut) : 0,
      input_modalities: inputModalities,
      effort,
      ...(isDefault ? { isDefault: true } : {}),
      ...(serviceTier ? { service_tier: serviceTier } : {}),
      ...(multiAgentVersion != null ? { multi_agent_version: multiAgentVersion } : {}),
      ...(upgrade != null ? { upgrade } : {}),
      ...(typeof supportsReasoningSummaries === "boolean" ? { supports_reasoning_summaries: supportsReasoningSummaries } : {}),
    });
  }
  out.sort((a, b) => (b.isDefault ? 1 : 0) - (a.isDefault ? 1 : 0));
  return out;
}

/** 判定给定 baseUrl 是否指向官方 OpenAI API 端点（空地址或 https://api.openai.com[/v1]） */
export function isOfficialOpenAiBaseUrl(rawBase) {
  const s = String(rawBase || "").trim();
  if (!s) return true;
  try {
    const u = new URL(s);
    if (u.protocol !== "https:") return false;
    if (u.hostname.toLowerCase() !== "api.openai.com") return false;
    if (u.port && u.port !== "443") return false;
    const p = u.pathname.replace(/\/+$/, "").toLowerCase();
    return p === "" || p === "/v1";
  } catch {
    return false;
  }
}

/** 区分官方 OAuth、官方 API Key 直连与第三方中转（Responses / Chat）路由 */
export function classifyCodexProviderRoute({ providerId = "", isOAuth = false, rawBase = "", wireApi = "responses" } = {}) {
  if (isOAuth || providerId === "codex-chatgpt") return "official-oauth";
  const w = String(wireApi || "responses").trim().toLowerCase();
  const isChat = w === "chat" || w === "chat_completions" || w === "chat-completions";
  if ((providerId === "codex-openai" || providerId === "openai") && isOfficialOpenAiBaseUrl(rawBase) && !isChat) {
    return "official-key";
  }
  return isChat ? "custom-chat" : "custom-responses";
}

/** 对日志中的账号标识脱敏（仅留 8 位哈希前缀，不落邮箱或原始 accountId） */
export function redactAccountTag(accountId) {
  const s = String(accountId || "").trim();
  if (!s || s === "anonymous") return "anonymous";
  return `acct#${crypto.createHash("sha256").update(s).digest("hex").slice(0, 8)}`;
}

/** 分离真值上下文窗口与自定义目录默认窗口（禁止根据自动压缩线反向放大假窗口） */
export function resolveCodexContextWindows({ modelSlug = "", windowsBySlug = null, explicitProviderWindow = 0 } = {}) {
  const slug = String(modelSlug || "").trim();
  const explicitWin = Number.isFinite(Number(explicitProviderWindow)) && Number(explicitProviderWindow) > 0
    ? Math.floor(Number(explicitProviderWindow))
    : 0;
  const slugWin = slug && windowsBySlug && typeof windowsBySlug === "object"
    ? (Number.isFinite(Number(windowsBySlug[slug])) && Number(windowsBySlug[slug]) > 0 ? Math.floor(Number(windowsBySlug[slug])) : 0)
    : 0;
  const knownContextWindow = slugWin || explicitWin || 0;
  const catalogContextWindow = explicitWin > 0 ? explicitWin : (slugWin > 0 ? slugWin : 200_000);
  return { knownContextWindow, catalogContextWindow };
}

/** 计算写进 Codex 分片 config.toml 的 model_auto_compact_token_limit 与 model_context_window（不污染 knownContextWindow） */
export function resolveCodexConfigWindows({
  allowCustomCatalog = false,
  knownContextWindow = 0,
  catalogContextWindow = 200_000,
  explicitModelWindow = 0,
  rawAutoCompactWindow = 0,
  effectivePercent = 95,
} = {}) {
  const known = Number.isFinite(Number(knownContextWindow)) && Number(knownContextWindow) > 0 ? Math.floor(Number(knownContextWindow)) : 0;
  const catWin = Number.isFinite(Number(catalogContextWindow)) && Number(catalogContextWindow) > 0 ? Math.floor(Number(catalogContextWindow)) : 200_000;
  const explicit = Number.isFinite(Number(explicitModelWindow)) && Number(explicitModelWindow) > 0 ? Math.floor(Number(explicitModelWindow)) : 0;
  const rawAc = Number.isFinite(Number(rawAutoCompactWindow)) && Number(rawAutoCompactWindow) > 0 ? Math.floor(Number(rawAutoCompactWindow)) : 0;
  const pctVal = Math.max(50, Math.min(100, Number(effectivePercent) || 95));
  const pct = pctVal / 100;

  let modelAutoCompactTokenLimit = rawAc;
  if (rawAc > 0 && known > 0) {
    const cap = allowCustomCatalog ? Math.max(1024, Math.floor(known * pct)) : known;
    modelAutoCompactTokenLimit = Math.min(rawAc, cap);
  }

  let modelContextWindow = 0;
  if (!allowCustomCatalog && explicit >= 1024 && explicit <= 16_777_216) {
    // 官方直连（如 codex-openai）无自定义 model_catalog.json，需显式下发 model_context_window 才在 codex-rs 生效
    modelContextWindow = explicit;
  } else if (allowCustomCatalog && known === 0 && modelAutoCompactTokenLimit > 0) {
    // 第三方中转站未声明上下文窗口但设了自动压缩线：上游 codex-rs 会把压缩线钳位到 (resolved_context_window * 9) / 10（90%），
    // 按 min(pct, 0.9) 反推 config.toml 的 model_context_window，防止压缩线被静默截断在 180k/284k；同时不污染 knownContextWindow 与 model_catalog.json
    const compactCapPct = Math.min(pctVal, 90);
    const needed = Math.ceil((Math.min(modelAutoCompactTokenLimit, 16_777_216) * 100) / compactCapPct);
    if (needed > catWin) modelContextWindow = Math.min(16_777_216, needed);
  }
  return { modelAutoCompactTokenLimit, modelContextWindow };
}

/** 提取厂商窗口/模型声明摘要，用于校验常驻分片是否已落后于厂商设置变更 */
export function providerWindowSigOf(prov) {
  if (!prov || typeof prov !== "object") return "";
  const cw = Number(prov.contextWindow) || 0;
  const def = String(prov.defaultModel || "").trim();
  const extras = Array.isArray(prov.extraModels)
    ? prov.extraModels.map((e) => `${String(e?.id || "").trim()}:${Number(e?.contextWindow) || 0}`).sort().join(",")
    : "";
  return `${def}|${cw}|${extras}`;
}

/** 已知已验签 Codex Android 工件摘要能力登记表（按 sha256Bin 绑定能力，绝不靠版本号大小猜能力） */
export const KNOWN_CODEX_ARTIFACT_CONTRACTS = Object.freeze({});
const P3_PATCH_RE = /0003|code[-_]?mode[-_]?direct[-_]?fallback|\bP3\b/i;

/**
 * 评估本地已安装 Codex 二进制的 P3 能力合同：
 *   · 伴生 codex-code-mode-host 存在 → 无需降级兼容目录
 *   · 优先查已验签工件 sha256Bin 合同表，其次查显式 capabilities / patches
 *   · 未知工件明确标为 unknown_artifact（known:false, requiresUpgrade:true），既不宣称具备 P3，也不擅自回填整张合成目录
 */
export function evaluateCodexArtifactContract(installState, { knownContracts = KNOWN_CODEX_ARTIFACT_CONTRACTS, hasCodeModeHost = false } = {}) {
  const sha = String(installState?.sha256Bin || "").trim().toLowerCase();
  if (hasCodeModeHost) {
    return { status: "code_mode_host", known: true, codeModeDirectFallback: true, compatCatalogRequired: false, requiresUpgrade: false, sha256Bin: sha };
  }
  const byDigest = sha && knownContracts && typeof knownContracts === "object" ? knownContracts[sha] : null;
  if (byDigest && typeof byDigest === "object") {
    const hasP3 = typeof byDigest.capabilities?.codeModeDirectFallback === "boolean"
      ? byDigest.capabilities.codeModeDirectFallback
      : (Array.isArray(byDigest.patches) ? byDigest.patches.some((p) => P3_PATCH_RE.test(String(p || ""))) : null);
    if (typeof hasP3 === "boolean") {
      return { status: hasP3 ? "verified_p3" : "verified_legacy_no_p3", known: true, codeModeDirectFallback: hasP3, compatCatalogRequired: !hasP3, requiresUpgrade: !hasP3, sha256Bin: sha };
    }
  }
  if (installState && typeof installState === "object") {
    if (installState.capabilities && typeof installState.capabilities.codeModeDirectFallback === "boolean") {
      const hasP3 = installState.capabilities.codeModeDirectFallback;
      return { status: hasP3 ? "verified_p3" : "verified_legacy_no_p3", known: true, codeModeDirectFallback: hasP3, compatCatalogRequired: !hasP3, requiresUpgrade: !hasP3, sha256Bin: sha };
    }
    if (Array.isArray(installState.patches) && installState.patches.length > 0) {
      const hasP3 = installState.patches.some((p) => P3_PATCH_RE.test(String(p || "")));
      return { status: hasP3 ? "verified_p3" : "verified_legacy_no_p3", known: true, codeModeDirectFallback: hasP3, compatCatalogRequired: !hasP3, requiresUpgrade: !hasP3, sha256Bin: sha };
    }
  }
  const hasArtifact = Boolean(installState && typeof installState === "object" && (sha || installState.version || installState.binPath));
  return { status: "unknown_artifact", known: false, codeModeDirectFallback: null, compatCatalogRequired: false, requiresUpgrade: hasArtifact, sha256Bin: sha };
}

/**
 * 按已验签工件的能力合同决定是否启用官方兼容 model_catalog_json 覆写：
 *   · 存在伴生 codex-code-mode-host 时绝不覆写
 *   · 显式 forceOfficialCompatCatalog=true 时启用
 *   · 仅当工件摘要或已验签能力合同显式确认缺少 P3 时启用受限兜底；未知工件不宣称兼容也不回填合成整表
 */
export function binaryRequiresOfficialCompatCatalog(installState, { forceOfficialCompatCatalog = false, hasCodeModeHost = false, knownContracts = KNOWN_CODEX_ARTIFACT_CONTRACTS } = {}) {
  if (hasCodeModeHost) return false;
  if (forceOfficialCompatCatalog === true) return true;
  return evaluateCodexArtifactContract(installState, { knownContracts, hasCodeModeHost }).compatCatalogRequired;
}

const AGY_NOISE_LINE = /^(warning|error|info|debug|trace|failed|available models?|models?:|note:)/i;
const AGY_ID_RE = /^[A-Za-z0-9][A-Za-z0-9._-]*$/;
const AGY_ALIAS_IDS = new Set(["opus", "sonnet", "haiku", "fable"]);
const AGY_LV_ORDER = ["none", "low", "medium", "high", "xhigh", "max"];

/** 固定档位模型识别：(Thinking) 不可调档位；单档固定名如 gpt-oss-120b-medium 只报自身档位 */
export function fixedEffortOf(rawId, rawName) {
  const id = String(rawId || ""), name = String(rawName || "");
  if (/\(thinking\)\s*$/i.test(name) || /-thinking$/i.test(id)) return { supported_levels: [], default_level: null };
  const nm = /^(.+?)\s*\((None|Low|Medium|High|XHigh|Max)\)$/i.exec(name);
  const lm = /^(.+)-(none|low|medium|high|xhigh|max)$/i.exec(id);
  if (nm && lm && nm[2].toLowerCase() === lm[2].toLowerCase()) {
    const lv = lm[2].toLowerCase();
    return { supported_levels: [lv], default_level: lv };
  }
  return null;
}

/**
 * 顺序无关解析 `agy models` 输出为归一化模型家族列表：
 *   · 仅当 id 尾部档位后缀与显示名括号档位一致且非 gpt-oss-* 固定名时归并到家族
 *   · 基础行与档位变体无论谁先出现都产出完全等价的结果，绝不抛 TypeError
 */
export function parseAgyModelsOutput(raw) {
  const clean = String(raw || "")
    .replace(/\r/g, "\n")
    .split("\n")
    .map((l) => l.trim())
    .filter((l) => l && !/Fetching available models|logging before google\.Init|please sign in/i.test(l));
  const map = new Map();
  const plainNames = new Map();
  for (const line of clean) {
    if (AGY_NOISE_LINE.test(line)) continue;
    const m = /^([A-Za-z0-9._:-]+)\s+(.+)$/.exec(line);
    if (!m) continue;
    const rawId = m[1], rawName = m[2].trim();
    if (!AGY_ID_RE.test(rawId)) continue;
    if (!/[-0-9]/.test(rawId) && !AGY_ALIAS_IDS.has(rawId.toLowerCase())) continue;
    const lm = /^(.+)-(none|low|medium|high|xhigh|max)$/.exec(rawId);
    const nm = /^(.+?)\s*\((None|Low|Medium|High|XHigh|Max)\)$/i.exec(rawName);
    if (lm && nm && lm[2].toLowerCase() === nm[2].toLowerCase() && !/^gpt-oss-/i.test(rawId)) {
      const baseId = lm[1], lv = lm[2].toLowerCase(), baseName = nm[1].trim();
      let rec = map.get(baseId);
      if (!rec) {
        rec = {
          id: baseId,
          name: plainNames.get(baseId) || baseName,
          context_window: 0,
          max_output_tokens: 0,
          input_modalities: ["text", "image"],
          effort: { supported_levels: [], default_level: "high" },
        };
        map.set(baseId, rec);
      } else if (!rec.effort) {
        rec.effort = { supported_levels: [], default_level: "high" };
      }
      if (!rec.effort.supported_levels.includes(lv)) rec.effort.supported_levels.push(lv);
    } else {
      plainNames.set(rawId, rawName);
      const existing = map.get(rawId);
      if (existing) {
        existing.name = rawName;
      } else {
        map.set(rawId, {
          id: rawId,
          name: rawName,
          context_window: 0,
          max_output_tokens: 0,
          input_modalities: ["text", "image"],
          effort: fixedEffortOf(rawId, rawName),
        });
      }
    }
  }
  const out = [];
  for (const rec of map.values()) {
    if (rec.effort) {
      rec.effort.supported_levels.sort((a, b) => AGY_LV_ORDER.indexOf(a) - AGY_LV_ORDER.indexOf(b));
      rec.effort.default_level = rec.effort.supported_levels.includes("high")
        ? "high"
        : rec.effort.supported_levels[rec.effort.supported_levels.length - 1] || null;
    }
    out.push(rec);
  }
  return out;
}
