package ha.chi.neo.ui.model;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Codex 模型推理力度（none / minimal / low / medium / high / xhigh / max）自动降级与能力表匹配器（纯 JVM）。
 * 优先精确命中；不支持时就近向下寻找可用档位，再无更低档时回退至模型默认档位或最低支持档位。
 */
public final class CodexEffortResolver {
    private CodexEffortResolver() {}

    /** 上游 Codex 协议推理强度档位，按算力从低到高排序。 */
    public enum EffortLevel {
        NONE("none", 0),
        MINIMAL("minimal", 1),
        LOW("low", 2),
        MEDIUM("medium", 3),
        HIGH("high", 4),
        XHIGH("xhigh", 5),
        MAX("max", 6),
        ULTRA("ultra", 7);

        private final String wireValue;
        private final int rank;

        EffortLevel(String wireValue, int rank) {
            this.wireValue = wireValue;
            this.rank = rank;
        }

        public String wireValue() {
            return wireValue;
        }

        public int rank() {
            return rank;
        }

        /** 解析协议线值（大小写不敏感，兼容 extra_high / extra-high 别名）。 */
        public static EffortLevel fromWire(String raw) {
            if (raw == null) return null;
            String norm = raw.trim().toLowerCase(Locale.ROOT);
            if (norm.isEmpty()) return null;
            if ("extra_high".equals(norm) || "extra-high".equals(norm)) return XHIGH;
            for (EffortLevel level : values()) {
                if (level.wireValue.equals(norm)) return level;
            }
            return null;
        }
    }

    /** 推理力度解析原因码。 */
    public enum ReasonCode {
        EXACT_MATCH,
        DOWNGRADED_NEAREST_LOWER,
        FALLBACK_MODEL_DEFAULT,
        FALLBACK_LOWEST_SUPPORTED,
        UNSPECIFIED_PREFERRED
    }

    /** 单个模型的推理力度与上下文能力表项（来自 model/list 响应）。 */
    public record ModelCapability(
        String slug,
        String displayName,
        List<EffortLevel> supportedEfforts,
        EffortLevel defaultEffort,
        boolean supportsVerbosity,
        int contextWindowTokens
    ) {
        public ModelCapability {
            slug = UiBlock.safe(slug).trim();
            displayName = UiBlock.safe(displayName).trim();
            if (displayName.isEmpty()) displayName = slug;
            supportedEfforts = normalizeEfforts(supportedEfforts);
            defaultEffort = defaultEffort == null ? EffortLevel.MEDIUM : defaultEffort;
            contextWindowTokens = Math.max(0, contextWindowTokens);
        }

        public boolean supports(EffortLevel level) {
            return level != null && supportedEfforts.contains(level);
        }

        /** 从 MiniJson 解析后的 model/list 单项 Map 解码能力表。 */
        public static ModelCapability fromJson(Map<String, Object> raw) {
            if (raw == null || raw.isEmpty()) {
                return new ModelCapability("", "", List.of(), EffortLevel.MEDIUM, false, 0);
            }
            String slug = MiniJson.str(raw, "slug", MiniJson.str(raw, "id", "")).trim();
            String name = MiniJson.str(raw, "displayName", MiniJson.str(raw, "name", slug));
            List<EffortLevel> levels = new ArrayList<>();
            Object rawLevels = raw.containsKey("supportedEfforts")
                ? raw.get("supportedEfforts")
                : MiniJson.asObj(raw.get("effort")).get("supported_levels");
            for (Object item : MiniJson.asArr(rawLevels)) {
                if (item instanceof String s) {
                    EffortLevel parsed = EffortLevel.fromWire(s);
                    if (parsed != null && !levels.contains(parsed)) levels.add(parsed);
                }
            }
            String defWire = MiniJson.str(raw, "defaultEffort",
                MiniJson.str(MiniJson.asObj(raw.get("effort")), "default_level", "medium"));
            EffortLevel def = EffortLevel.fromWire(defWire);
            if (def == null) def = levels.isEmpty() ? EffortLevel.MEDIUM : levels.get(0);
            boolean verbosity = MiniJson.bool(raw, "supportsVerbosity", false);
            int ctxWin = Math.max(0, MiniJson.numInt(raw, "contextWindowTokens",
                MiniJson.numInt(raw, "context_window", 0)));
            return new ModelCapability(slug, name, levels, def, verbosity, ctxWin);
        }
    }

    /** 推理力度匹配结果：含最终生效档位、用户偏好档位、是否发生降级及原因码。 */
    public record Resolution(
        EffortLevel effective,
        EffortLevel preferred,
        boolean downgraded,
        ReasonCode reasonCode
    ) {
        public Resolution {
            effective = effective == null ? EffortLevel.MEDIUM : effective;
            preferred = preferred == null ? effective : preferred;
            reasonCode = reasonCode == null ? ReasonCode.EXACT_MATCH : reasonCode;
        }
    }

    /** 根据用户偏好与目标模型能力表解析最终推理力度。 */
    public static Resolution resolve(EffortLevel preferred, ModelCapability model) {
        if (model == null) {
            if (preferred == null) {
                return new Resolution(EffortLevel.MEDIUM, EffortLevel.MEDIUM, false, ReasonCode.UNSPECIFIED_PREFERRED);
            }
            return new Resolution(preferred, preferred, false, ReasonCode.EXACT_MATCH);
        }
        List<EffortLevel> supported = model.supportedEfforts();
        if (preferred == null) {
            EffortLevel chosen = pickDefault(model, supported);
            return new Resolution(chosen, chosen, false, ReasonCode.UNSPECIFIED_PREFERRED);
        }
        if (supported.isEmpty()) {
            EffortLevel def = model.defaultEffort();
            boolean changed = def != preferred;
            return new Resolution(
                def,
                preferred,
                changed,
                changed ? ReasonCode.FALLBACK_MODEL_DEFAULT : ReasonCode.EXACT_MATCH
            );
        }
        if (supported.contains(preferred)) {
            return new Resolution(preferred, preferred, false, ReasonCode.EXACT_MATCH);
        }
        EffortLevel nearestLower = null;
        for (EffortLevel candidate : supported) {
            if (candidate.rank() < preferred.rank()) {
                if (nearestLower == null || candidate.rank() > nearestLower.rank()) {
                    nearestLower = candidate;
                }
            }
        }
        if (nearestLower != null) {
            return new Resolution(nearestLower, preferred, true, ReasonCode.DOWNGRADED_NEAREST_LOWER);
        }
        if (supported.contains(model.defaultEffort())) {
            return new Resolution(model.defaultEffort(), preferred, true, ReasonCode.FALLBACK_MODEL_DEFAULT);
        }
        EffortLevel lowest = supported.get(0);
        for (EffortLevel candidate : supported) {
            if (candidate.rank() < lowest.rank()) lowest = candidate;
        }
        return new Resolution(lowest, preferred, true, ReasonCode.FALLBACK_LOWEST_SUPPORTED);
    }

    /** 支持协议字符串入参的快捷解析入口。 */
    public static Resolution resolve(String preferredWire, ModelCapability model) {
        return resolve(EffortLevel.fromWire(preferredWire), model);
    }

    /** 面向 UI 选单的线值解析结果（支持透传未枚举但模型明确声明的档位）。 */
    public record WireResolution(String effectiveWire, String preferredWire, boolean downgraded) {}

    /** 按模型上报的可选档位列表解析偏好线值；命中列表或列表为空时原样保留，绝不静默误降级。 */
    public static WireResolution resolveWire(String preferredWire, String modelSlug, List<String> availableLevels) {
        String pref = UiBlock.safe(preferredWire).trim();
        if (pref.isEmpty()) return new WireResolution("", "", false);
        if (availableLevels == null || availableLevels.isEmpty()) {
            return new WireResolution(pref, pref, false);
        }
        List<EffortLevel> supported = new ArrayList<>();
        for (String lv : availableLevels) {
            if (lv == null) continue;
            String trimmed = lv.trim();
            if (trimmed.isEmpty()) continue;
            if (trimmed.equalsIgnoreCase(pref)) return new WireResolution(trimmed, pref, false);
            EffortLevel parsed = EffortLevel.fromWire(trimmed);
            if (parsed != null && !supported.contains(parsed)) supported.add(parsed);
        }
        EffortLevel parsedPref = EffortLevel.fromWire(pref);
        if (parsedPref == null || supported.isEmpty()) return new WireResolution(pref, pref, false);
        EffortLevel def = supported.contains(EffortLevel.MEDIUM) ? EffortLevel.MEDIUM : supported.get(0);
        ModelCapability cap = new ModelCapability(modelSlug, modelSlug, supported, def, false, 0);
        Resolution res = resolve(parsedPref, cap);
        return new WireResolution(res.effective().wireValue(), res.preferred().wireValue(), res.downgraded());
    }

    /** 按 modelSlug 在能力目录中查找匹配模型并解析推理力度；未命中目录时保持偏好值。 */
    public static Resolution resolveFromCatalog(
        String preferredWire,
        String modelSlug,
        List<ModelCapability> catalog
    ) {
        ModelCapability matched = findModel(modelSlug, catalog);
        return resolve(EffortLevel.fromWire(preferredWire), matched);
    }

    /** 在能力目录中按 slug（忽略大小写与首尾空白）查找模型能力表项。 */
    public static ModelCapability findModel(String modelSlug, List<ModelCapability> catalog) {
        if (modelSlug == null || catalog == null || catalog.isEmpty()) return null;
        String want = modelSlug.trim();
        if (want.isEmpty()) return null;
        for (ModelCapability cap : catalog) {
            if (cap != null && cap.slug().equalsIgnoreCase(want)) return cap;
        }
        return null;
    }

    private static final List<String> STANDARD_THREE = List.of("low", "medium", "high");
    private static final List<String> STANDARD_FOUR = List.of("low", "medium", "high", "xhigh");
    private static final List<String> STANDARD_FIVE = List.of("low", "medium", "high", "xhigh", "max");

    /** 按已知 Codex 模型族与目录上报档位计算当前模型支持的推理力度列表（与 engine-catalog.mjs 对齐）。 */
    public static List<String> supportedEffortsForModel(String modelSlug, List<String> catalogLevels) {
        List<String> modelCap = knownModelEfforts(modelSlug);
        if (catalogLevels == null || catalogLevels.isEmpty()) {
            return modelCap != null ? modelCap : STANDARD_FIVE;
        }
        List<String> cleaned = new ArrayList<>();
        for (String lv : catalogLevels) {
            if (lv == null) continue;
            String t = lv.trim();
            if (!t.isEmpty() && !cleaned.contains(t)) cleaned.add(t);
        }
        if (cleaned.isEmpty()) return modelCap != null ? modelCap : STANDARD_FIVE;
        if (modelCap == null) return Collections.unmodifiableList(cleaned);
        List<String> filtered = new ArrayList<>();
        for (String lv : cleaned) {
            if (containsIgnoreCase(modelCap, lv)) filtered.add(lv);
        }
        return filtered.isEmpty() ? modelCap : Collections.unmodifiableList(filtered);
    }

    private static List<String> knownModelEfforts(String modelSlug) {
        String s = UiBlock.safe(modelSlug).trim().toLowerCase(Locale.ROOT);
        if (s.isEmpty()) return null;
        if (s.contains("codex-mini") || s.equals("o3") || s.startsWith("o3-")
            || s.equals("o4-mini") || s.startsWith("o4-mini-")) {
            return STANDARD_THREE;
        }
        if (s.startsWith("gpt-5.4") || s.startsWith("gpt-5.3-codex")
            || s.startsWith("gpt-5.2-codex") || s.startsWith("gpt-5.1-codex-max")) {
            return STANDARD_FOUR;
        }
        return null;
    }

    private static boolean containsIgnoreCase(List<String> list, String target) {
        for (String item : list) if (item.equalsIgnoreCase(target)) return true;
        return false;
    }

    private static EffortLevel pickDefault(ModelCapability model, List<EffortLevel> supported) {
        if (supported.isEmpty()) return model.defaultEffort();
        if (supported.contains(model.defaultEffort())) return model.defaultEffort();
        return supported.get(0);
    }

    private static List<EffortLevel> normalizeEfforts(List<EffortLevel> raw) {
        if (raw == null || raw.isEmpty()) return List.of();
        List<EffortLevel> copy = new ArrayList<>(raw.size());
        for (EffortLevel level : raw) {
            if (level != null && !copy.contains(level)) copy.add(level);
        }
        copy.sort((a, b) -> Integer.compare(a.rank(), b.rank()));
        return Collections.unmodifiableList(copy);
    }
}
