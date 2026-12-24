// 纯模型编解码与白名单校验（L0 零依赖叶模块：无 IO、无可变状态，供 providers.mjs 与 models.mjs 向下共享）

export const MODEL_ID_RE = /^[^\s,\p{Cc}\p{Cf}]{1,128}$/u;

export const okWindow = (n) => Number.isInteger(n) && n >= 1024 && n <= 16777216;

export function extraModelsOf(p) {
  const seen = new Set(), out = [];
  for (const e of Array.isArray(p && p.extraModels) ? p.extraModels : []) {
    const id = e && typeof e.id === "string" ? e.id.trim() : "";
    if (!MODEL_ID_RE.test(id) || seen.has(id)) continue;
    seen.add(id);
    const rawCw = e.contextWindow;
    const cw = (rawCw != null && rawCw !== "" && typeof rawCw !== "boolean" && typeof rawCw !== "object" && okWindow(Number(rawCw))) ? Number(rawCw) : 0;
    out.push({ id, contextWindow: cw });
    if (out.length >= 64) break;
  }
  return out;
}

/** 配置文件里的模型清单形状校验：防手改/分享配置里的坏条目让 /model、/effort 或启动抛 TypeError（审查 11-05）。 */
export function cleanModel(m) {
  if (!m || typeof m !== "object") return null;
  const id = typeof m.id === "string" ? m.id.trim().slice(0, 200) : "";
  if (!id) return null;
  const out = { ...m, id, name: typeof m.name === "string" ? m.name.slice(0, 200) : id };
  const lv = out.effort && out.effort.supported_levels;
  if (out.effort && typeof out.effort === "object" && Array.isArray(lv)) {
    out.effort = { ...out.effort, supported_levels: lv.filter((x) => typeof x === "string").slice(0, 32) };
  } else {
    delete out.effort;
  }
  for (const k of ["context_window", "max_output_tokens"]) {
    if (!Number.isFinite(out[k]) || out[k] < 0) delete out[k];
  }
  if (!Array.isArray(out.input_modalities)) delete out.input_modalities;
  return out;
}

export function cleanModels(a) {
  return Array.isArray(a) ? a.slice(0, 500).map(cleanModel).filter(Boolean) : [];
}

const EFFORT_LEVELS = ["none", "minimal", "low", "medium", "high", "xhigh", "max", "ultra", "persistent"];
const INPUT_MODALITIES = ["text", "image", "audio", "video", "pdf", "document", "file"];

function firstPositiveNum(...cands) {
  for (const v of cands) {
    if (v == null || v === "" || typeof v === "boolean" || typeof v === "object") continue;
    const n = Number(v);
    if (Number.isFinite(n) && n > 0) return n;
  }
  return 0;
}

/** 把不同厂商的 /models 响应归一成同一种形状。
 *  两家形状不同：DeepSeek 用 context_window/max_output_tokens/effort.supported_levels，
 *  官方 /v1/models 用 max_input_tokens/max_tokens/capabilities.*（能力位里带 supported 标记）。 */
export function normalizeModels(j) {
  const raw = Array.isArray(j && j.data) ? j.data
            : Array.isArray(j && j.models) ? j.models : [];
  return raw.filter((m) => m && (m.id || m.name)).map((m) => {
    const normId = String(m.id || String(m.name || "").replace(/^models\//, ""));
    const caps = m.capabilities || {};
    // 官方形状：effort 档位散在 capabilities.effort 底下，键名就是档位名
    // 只收形状对的：档位进命令行，supported_levels 不是数组的话 includes 直接抛错（v0514 复核）
    let effort = m.effort && typeof m.effort === "object" && Array.isArray(m.effort.supported_levels)
      ? {
          supported_levels: m.effort.supported_levels.filter((x) => EFFORT_LEVELS.includes(x)),
          default_level: EFFORT_LEVELS.includes(m.effort.default_level) ? m.effort.default_level : null,
        }
      : null;
    if (!effort && caps.effort && typeof caps.effort === "object") {
      const lv = EFFORT_LEVELS.filter((k) => caps.effort[k] && caps.effort[k].supported);
      if (lv.length) effort = { supported_levels: lv, default_level: "high" };
    }
    // 只认已知的输入类型：这串会显示在界面上，厂商 / 第三方接口返回什么都不能原样透传（审查 v0.5.5 Web-M1）
    let mods = Array.isArray(m.input_modalities) ? m.input_modalities.filter((x) => INPUT_MODALITIES.includes(x)) : null;
    if (!mods || !mods.length) {
      const img = caps.image_input && caps.image_input.supported;
      mods = img ? ["text", "image"] : ["text"];
    }
    // id / 名字限长：清单可以是导入配置里的内嵌 data:，选中的 id 会进 agy ACP 会话配置（v0514 复核）
    return {
      id: normId.slice(0, 200),
      name: String(m.displayName || m.display_name || (m.id ? m.name : normId) || normId).slice(0, 200),
      context_window: firstPositiveNum(m.context_window, m.contextWindow, m.context_length, m.max_model_len, m.max_allowed_size, m.max_input_tokens, m.input_token_limit, m.inputTokenLimit),
      max_output_tokens: firstPositiveNum(m.max_output_tokens, m.maxOutputTokens, m.max_tokens, m.output_token_limit, m.outputTokenLimit),
      input_modalities: mods,
      effort,
    };
  });
}
