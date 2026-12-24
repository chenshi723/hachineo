package ha.chi.neo.ui.model;

import ha.chi.neo.ui.model.SettingsProviderModels.KeyFormDraft;
import ha.chi.neo.ui.model.SettingsProviderModels.ProviderEntry;
import ha.chi.neo.ui.model.SettingsProviderModels.SavePayloadResult;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 纯 JVM 提供方密钥表单校验、脏检与请求载荷构造单一真相源（零 android.* / org.json.*）。
 * 对齐 gateway/gw/providers.mjs 与 gateway/gw/openaicompat.mjs（含 maxConcurrency 省略/显式清空/边界语义）。
 */
public final class ProviderKeyFormRules {
    public static final int CTX_WINDOW_MIN = 1024;
    public static final int CTX_WINDOW_MAX = 16_777_216;
    public static final int OPENAI_MAX_CONCURRENCY_MIN = 1;
    public static final int OPENAI_MAX_CONCURRENCY_MAX = 16;
    public static final int OPENAI_MAX_CONCURRENCY_DEFAULT = 6;
    public static final String ERR_EXTRA_LINE_INVALID = "extra_line_invalid";
    public static final String ERR_BAD_MAX_CONCURRENCY = "bad_max_concurrency";

    private static final Pattern WIN_SPEC_RE = Pattern.compile("^(\\d+(?:\\.\\d+)?)\\s*([km]?)$", Pattern.CASE_INSENSITIVE);
    private static final Pattern NUM_SEP_RE = Pattern.compile("[,_](?=\\d)");
    private static final Pattern ZERO_ONLY_RE = Pattern.compile("^0+(?:\\.0+)?$");
    private static final Pattern DIGITS_ONLY_RE = Pattern.compile("^\\d+$");

    private ProviderKeyFormRules() {}

    public enum ConcurrencyState { BLANK, VALID, INVALID }

    public record ConcurrencySpec(ConcurrencyState state, int value) {
        public static final ConcurrencySpec BLANK = new ConcurrencySpec(ConcurrencyState.BLANK, 0);
        public static final ConcurrencySpec INVALID = new ConcurrencySpec(ConcurrencyState.INVALID, 0);

        public boolean isBlank() { return state == ConcurrencyState.BLANK; }
        public boolean isValid() { return state == ConcurrencyState.VALID; }
        public boolean isInvalid() { return state == ConcurrencyState.INVALID; }
    }

    /** 提供方是否支持配置并行会话上限（对齐 gateway/gw/providers.mjs:385,431）。 */
    public static boolean isMaxConcurrencyWritable(ProviderEntry p) {
        return p != null && p.custom() && p.isOpenAi();
    }

    /** 提供方当前回显在输入框中的并行会话上限基准文本。 */
    public static String baselineMaxConcurrencyText(ProviderEntry p) {
        if (!isMaxConcurrencyWritable(p) || p.maxConcurrency() <= 0) return "";
        return String.valueOf(p.maxConcurrency());
    }

    /** 严格解析 OpenAI 并行会话上限（对齐 gateway/gw/openaicompat.mjs:48-63）。 */
    public static ConcurrencySpec parseMaxConcurrencySpec(String raw) {
        if (raw == null) return ConcurrencySpec.BLANK;
        String t = raw.trim();
        if (t.isEmpty()) return ConcurrencySpec.BLANK;
        if (!DIGITS_ONLY_RE.matcher(t).matches()) return ConcurrencySpec.INVALID;
        int firstNonZero = 0;
        while (firstNonZero < t.length() && t.charAt(firstNonZero) == '0') firstNonZero++;
        if (firstNonZero == t.length()) return ConcurrencySpec.INVALID;
        String stripped = t.substring(firstNonZero);
        if (stripped.length() > 2) return ConcurrencySpec.INVALID;
        int n = Integer.parseInt(stripped);
        if (n < OPENAI_MAX_CONCURRENCY_MIN || n > OPENAI_MAX_CONCURRENCY_MAX) return ConcurrencySpec.INVALID;
        return new ConcurrencySpec(ConcurrencyState.VALID, n);
    }

    /** 并行会话上限是否相对服务端基准变脏（含非法输入拦截与显式清空）。 */
    public static boolean isMaxConcurrencyDirty(KeyFormDraft d, ProviderEntry p) {
        if (d == null || !isMaxConcurrencyWritable(p)) return false;
        ConcurrencySpec spec = parseMaxConcurrencySpec(d.maxConcurrencyText());
        if (spec.isInvalid()) return true;
        int orig = p.maxConcurrency();
        if (spec.isBlank()) return orig > 0;
        return spec.value() != orig;
    }

    /** 自定义提供方表单是否相对服务端基准变脏（含 OpenAI 并行会话上限）。 */
    public static boolean isDirtyCustom(KeyFormDraft d, ProviderEntry p) {
        if (d == null || p == null || !p.custom()) return false;
        String origCtx = p.contextWindow() > 0 ? String.valueOf(p.contextWindow()) : "";
        return !d.baseUrl().trim().equals(p.baseUrl().trim())
            || !d.defaultModel().trim().equals(p.defaultModel().trim())
            || !d.fastModel().trim().equals(p.fastModel().trim())
            || !d.modelsUrl().trim().equals(p.modelsUrl().trim())
            || !d.contextWindowText().trim().equals(origCtx)
            || !d.extraModelsText().trim().equals(p.extraModelsText().trim())
            || d.inlineImages() != p.inlineImages()
            || isMaxConcurrencyDirty(d, p);
    }

    public static SavePayloadResult buildSavePayload(KeyFormDraft d) {
        if (d == null) return new SavePayloadResult(false, Map.of(), "missing draft", 0);
        boolean hasConc = !d.maxConcurrencyText().trim().isEmpty();
        boolean hasCustom = !d.baseUrl().trim().isEmpty()
            || !d.defaultModel().trim().isEmpty()
            || !d.fastModel().trim().isEmpty()
            || !d.modelsUrl().trim().isEmpty()
            || !d.contextWindowText().trim().isEmpty()
            || !d.extraModelsText().trim().isEmpty()
            || d.inlineImages()
            || hasConc;
        return buildSavePayloadInternal(d, hasCustom, hasConc, false, 0, hasCustom, true);
    }

    public static SavePayloadResult buildSavePayload(KeyFormDraft d, ProviderEntry p, boolean isSaveAction) {
        if (d == null || p == null) return new SavePayloadResult(false, Map.of(), "missing provider", 0);
        return buildSavePayloadInternal(
            d, p.custom(), isMaxConcurrencyWritable(p), p.hasKey(), p.maxConcurrency(),
            isDirtyCustom(d, p), isSaveAction
        );
    }

    private static SavePayloadResult buildSavePayloadInternal(
        KeyFormDraft d, boolean isCustom, boolean supportsMaxConc,
        boolean hasKey, int origMaxConc, boolean dirty, boolean isSave
    ) {
        String key = d.apiKey().trim();
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("id", d.providerId().trim());
        body.put("apiKey", key);
        if (isCustom && (isSave || !key.isEmpty() || dirty)) {
            String defModel = d.defaultModel().trim();
            if (defModel.isEmpty()) return new SavePayloadResult(false, Map.of(), "默认模型名必填", 0);
            if (isSave && key.isEmpty() && !hasKey && !dirty) {
                return new SavePayloadResult(false, Map.of(), "先把 API Key 粘进来再保存", 0);
            }
            int cw = parseWindowSpec(d.contextWindowText());
            if (cw < 0) {
                return new SavePayloadResult(false, Map.of(), "上下文窗口填 1024 到 16777216 之间的整数，也可以写 256k、1m", 0);
            }
            List<Map<String, Object>> extra = new ArrayList<>();
            List<String> seen = new ArrayList<>();
            String[] lines = d.extraModelsText().split("\n", -1);
            for (int i = 0; i < lines.length; i++) {
                String ln = lines[i].trim();
                if (ln.isEmpty()) continue;
                String[] parts = ln.split("\\s+", 2);
                String mid = parts[0];
                if (mid.isEmpty() || mid.indexOf(',') >= 0) {
                    return new SavePayloadResult(false, Map.of(), ERR_EXTRA_LINE_INVALID, i + 1);
                }
                int w = 0;
                if (parts.length == 2) {
                    Matcher wm = WIN_SPEC_RE.matcher(NUM_SEP_RE.matcher(parts[1]).replaceAll(""));
                    if (!wm.matches()) {
                        return new SavePayloadResult(false, Map.of(), ERR_EXTRA_LINE_INVALID, i + 1);
                    }
                    w = scaleWindow(wm.group(1), wm.group(2));
                    if (w < CTX_WINDOW_MIN || w > CTX_WINDOW_MAX) {
                        return new SavePayloadResult(
                            false, Map.of(), "上下文窗口填 1024 到 16777216 之间的整数，也可以写 256k、1m", i + 1
                        );
                    }
                }
                if (!seen.contains(mid)) {
                    seen.add(mid);
                    Map<String, Object> item = new LinkedHashMap<>();
                    item.put("id", mid);
                    item.put("contextWindow", w);
                    extra.add(item);
                }
            }
            if (supportsMaxConc) {
                ConcurrencySpec spec = parseMaxConcurrencySpec(d.maxConcurrencyText());
                if (spec.isInvalid()) return new SavePayloadResult(false, Map.of(), ERR_BAD_MAX_CONCURRENCY, 0);
                if (spec.isBlank()) {
                    if (origMaxConc > 0) body.put("maxConcurrency", null);
                } else if (spec.value() != origMaxConc) {
                    body.put("maxConcurrency", Integer.valueOf(spec.value()));
                }
            }
            body.put("baseUrl", d.baseUrl().trim());
            body.put("defaultModel", defModel);
            body.put("fastModel", d.fastModel().trim());
            body.put("modelsUrl", d.modelsUrl().trim());
            body.put("inlineImages", d.inlineImages());
            body.put("contextWindow", cw);
            body.put("extraModels", extra);
        } else if (isSave && key.isEmpty() && !hasKey) {
            return new SavePayloadResult(false, Map.of(), "先把 API Key 粘进来再保存", 0);
        }
        return new SavePayloadResult(true, body, "", 0);
    }

    /** 解析上下文窗口写法（如 1m、256k、131072）；空/0 返回 0，非法返回 -1。 */
    public static int parseWindowSpec(String raw) {
        if (raw == null) return 0;
        String cw = ZERO_ONLY_RE.matcher(raw.trim().replace(",", "").replace("_", "")).replaceFirst("");
        if (cw.isEmpty()) return 0;
        Matcher m = WIN_SPEC_RE.matcher(cw);
        if (!m.matches()) return -1;
        int v = scaleWindow(m.group(1), m.group(2));
        return (v >= CTX_WINDOW_MIN && v <= CTX_WINDOW_MAX) ? v : -1;
    }

    private static int scaleWindow(String numStr, String unit) {
        try {
            double mul = "k".equalsIgnoreCase(unit) ? 1024.0 : ("m".equalsIgnoreCase(unit) ? 1_048_576.0 : 1.0);
            double v = Double.parseDouble(numStr) * mul;
            return (!Double.isFinite(v) || v > CTX_WINDOW_MAX) ? -1 : (int) Math.round(v);
        } catch (NumberFormatException ignored) { /* 非法窗口数字 */ return -1; }
    }
}
