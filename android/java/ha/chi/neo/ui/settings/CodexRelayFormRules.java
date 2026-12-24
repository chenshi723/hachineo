package ha.chi.neo.ui.settings;

import ha.chi.neo.ui.model.ProviderKeyFormRules;
import ha.chi.neo.ui.model.SettingsProviderModels.ExtraModel;
import ha.chi.neo.ui.model.SettingsProviderModels.ProviderEntry;
import ha.chi.neo.ui.net.SettingsLoginClient;
import ha.chi.neo.ui.theme.NativeTheme;

import java.net.URI;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Codnexture 中转站表单纯规则 helper（输入校验、URL 归属比对与本地 ProviderEntry 缓存更新）。
 */
final class CodexRelayFormRules {
    static final String OPENAI_DEFAULT_BASE_URL = "https://api.openai.com/v1";

    record ExtraModelsResult(
        boolean ok, List<Map<String, Object>> payload, List<ExtraModel> models, String errorMessage
    ) {}

    record RelayPrecheckResult(
        boolean ok, int contextWindow, List<Map<String, Object>> extraPayload,
        List<ExtraModel> extraModels, String errorMessage
    ) {}

    private CodexRelayFormRules() {}

    static boolean canUseProvider(ProviderEntry p) {
        return p != null && !p.active() && p.hasKey() && (!p.custom() || !p.baseUrl().trim().isEmpty());
    }

    static String resolveEffectiveBaseUrl(ProviderEntry p, String rawInput) {
        if (p != null && !p.custom()) return p.baseUrl();
        return rawInput == null ? "" : rawInput.trim();
    }

    static String resolveSavedBaseUrl(ProviderEntry p, String sentBaseUrl, String serverBaseUrl) {
        String srv = serverBaseUrl == null ? "" : serverBaseUrl.trim();
        if (p != null && !p.custom()) return !srv.isEmpty() ? srv : p.baseUrl();
        return !srv.isEmpty() || (sentBaseUrl != null && sentBaseUrl.trim().isEmpty()) ? srv : sentBaseUrl.trim();
    }

    static boolean sameEffectiveOrigin(String prevBase, String nextBase) {
        String a = prevBase == null || prevBase.trim().isEmpty() ? OPENAI_DEFAULT_BASE_URL : prevBase;
        String b = nextBase == null || nextBase.trim().isEmpty() ? OPENAI_DEFAULT_BASE_URL : nextBase;
        String[] pa = parseHostAndOrigin(a), pb = parseHostAndOrigin(b);
        return pa != null && pb != null && pa[1].equals(pb[1]);
    }

    static String precheckMissingKeyError(ProviderEntry p, String rawBaseUrl, String apiKey) {
        if (apiKey != null && !apiKey.trim().isEmpty()) return "";
        if (p == null || !p.hasKey()) return NativeTheme.t("先把 API Key 粘进来再保存");
        if (p.custom() && !sameEffectiveOrigin(p.baseUrl(), rawBaseUrl)) {
            return NativeTheme.t("更换接口地址域名时，需重新填写 API Key");
        }
        return "";
    }

    static String resolveFetchBaseUrl(String providerId, String rawBaseUrl) {
        String trimmed = rawBaseUrl == null ? "" : rawBaseUrl.trim();
        return (trimmed.isEmpty() && "codex-openai".equals(providerId)) ? OPENAI_DEFAULT_BASE_URL : trimmed;
    }

    static int parseContextWindowInput(String raw) {
        return ProviderKeyFormRules.parseWindowSpec(raw);
    }

    static ExtraModelsResult parseExtraModels(String raw) {
        List<Map<String, Object>> payload = new ArrayList<>();
        List<ExtraModel> models = new ArrayList<>();
        if (raw == null || raw.trim().isEmpty()) return new ExtraModelsResult(true, payload, models, "");
        Set<String> seen = new LinkedHashSet<>();
        String[] lines = raw.split("\\r?\\n", -1);
        for (int i = 0; i < lines.length; i++) {
            String t = lines[i].trim();
            if (t.isEmpty()) continue;
            String[] parts = t.split("\\s+", 2);
            String id = parts[0].trim();
            if (id.isEmpty() || id.indexOf(',') >= 0) {
                return new ExtraModelsResult(false, List.of(), List.of(),
                    NativeTheme.f("更多模型第 {0} 行看不懂：写成「模型名」或「模型名 窗口」，窗口如 256k、1m", i + 1));
            }
            int win = 0;
            if (parts.length == 2) {
                win = ProviderKeyFormRules.parseWindowSpec(parts[1]);
                if (win <= 0) {
                    return new ExtraModelsResult(false, List.of(), List.of(),
                        NativeTheme.f("更多模型第 {0} 行看不懂：写成「模型名」或「模型名 窗口」，窗口如 256k、1m", i + 1));
                }
            }
            if (!seen.add(id)) continue;
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("id", id);
            if (win > 0) item.put("contextWindow", win);
            payload.add(item);
            models.add(new ExtraModel(id, win));
        }
        return new ExtraModelsResult(true, payload, models, "");
    }

    static RelayPrecheckResult precheckSaveInputs(
        ProviderEntry p, String baseUrl, String apiKey, String rawCtxWin, String rawExtraModels
    ) { return precheckSaveInputs(p, baseUrl, apiKey, rawCtxWin, rawExtraModels, false); }

    static RelayPrecheckResult precheckSaveInputs(
        ProviderEntry p, String baseUrl, String apiKey, String rawCtxWin, String rawExtraModels, boolean creatingNew
    ) {
        if (creatingNew && (baseUrl == null || baseUrl.trim().isEmpty())) {
            return new RelayPrecheckResult(false, -1, List.of(), List.of(), NativeTheme.t("还没填接口地址"));
        }
        String missingErr = precheckMissingKeyError(p, baseUrl, apiKey);
        if (!missingErr.isEmpty()) return new RelayPrecheckResult(false, -1, List.of(), List.of(), missingErr);
        int parsedWin = parseContextWindowInput(rawCtxWin);
        if (parsedWin < 0) {
            return new RelayPrecheckResult(false, -1, List.of(), List.of(),
                NativeTheme.t("上下文上限填 1024–16777216，或写 128k、200k、1m"));
        }
        ExtraModelsResult extras = parseExtraModels(rawExtraModels);
        if (!extras.ok()) {
            return new RelayPrecheckResult(false, -1, List.of(), List.of(), extras.errorMessage());
        }
        return new RelayPrecheckResult(true, parsedWin, extras.payload(), extras.models(), "");
    }

    static ProviderEntry draftProviderForNew() {
        return new ProviderEntry(
            "", NativeTheme.t("新增兼容接口"), "Add Compatible Endpoint", "codex", true, false, false,
            "", "", "bearer", "codex-relay", SettingsLoginClient.WIRE_API_CHAT_COMPLETIONS,
            "", "", true, 0, 0, List.of(), "",
            NativeTheme.t("填写 OpenAI 兼容接口地址与 API Key，可同时配置多个接口并随时切换"),
            "Enter an OpenAI-compatible API base URL and API key. You can configure multiple endpoints and switch anytime.",
            false, "", false, false, false
        );
    }

    static String editableLabelFor(ProviderEntry p) {
        if (p == null || !p.custom()) return "";
        String lbl = p.label().trim();
        if (lbl.isEmpty() || "自定义接口 (Responses / Chat)".equals(lbl) || "Custom API Endpoint (Responses / Chat)".equals(lbl)) return "";
        if (p.isDynamicCodexCustom()) {
            String suf = p.id().substring(13);
            if (("自定义接口 (" + suf + ")").equals(lbl) || ("Custom API Endpoint (" + suf + ")").equals(lbl)) return "";
        }
        return lbl;
    }

    static ProviderEntry resolveFetchProvider(ProviderEntry p) {
        if (p == null || !"codex-openai".equals(p.id()) || !p.baseUrl().trim().isEmpty()) return p;
        return withSavedConfig(p, OPENAI_DEFAULT_BASE_URL, p.hasKey(), p.wireApi(),
            p.defaultModel(), p.extraModels(), p.contextWindow());
    }

    static ProviderEntry withSavedConfig(
        ProviderEntry p, String baseUrl, boolean hasKey, String wireApi,
        String defaultModel, List<ExtraModel> extraModels, int contextWindow
    ) { return withSavedConfig(p, baseUrl, hasKey, wireApi, defaultModel, extraModels, contextWindow, null, null); }

    static ProviderEntry withSavedConfig(
        ProviderEntry p, String baseUrl, boolean hasKey, String wireApi,
        String defaultModel, List<ExtraModel> extraModels, int contextWindow, String newId, String newLabel
    ) {
        String normWire = (wireApi == null || wireApi.trim().isEmpty())
            ? p.wireApi() : SettingsLoginClient.normalizeWireApi(wireApi);
        String id = (newId != null && !newId.trim().isEmpty()) ? newId.trim() : p.id();
        String cleanLabel = newLabel == null ? "" : newLabel.trim();
        String lbl = !cleanLabel.isEmpty() ? cleanLabel : p.label();
        String lblEn = !cleanLabel.isEmpty() ? cleanLabel : p.labelEn();
        return new ProviderEntry(
            id, lbl, lblEn, p.group(), p.custom(), p.login(),
            p.nativeModels(), baseUrl, p.modelsUrl(), p.authStyle(), p.protocol(), normWire,
            defaultModel == null ? p.defaultModel() : defaultModel.trim(),
            p.fastModel(), p.inlineImages(), Math.max(0, contextWindow),
            p.maxConcurrency(), extraModels == null ? p.extraModels() : extraModels, p.keyUrl(),
            p.hint(), p.hintEn(), hasKey, hasKey ? p.keyTail() : "",
            p.noAcpKeyChannel(), p.plainHttp(), p.active()
        );
    }

    static ProviderEntry withClearedKey(ProviderEntry p) {
        return withSavedConfig(p, p.baseUrl(), false, p.wireApi(), p.defaultModel(), p.extraModels(), p.contextWindow());
    }

    static boolean isUnsavedLoopback(String rawUrl, String savedBaseUrl) {
        String[] cur = parseHostAndOrigin(rawUrl);
        if (cur == null || !SettingsLoginClient.isLoopbackHost(cur[0])) return false;
        String[] saved = parseHostAndOrigin(savedBaseUrl);
        return saved == null || !cur[1].equals(saved[1]);
    }

    private static String[] parseHostAndOrigin(String raw) {
        if (raw == null || raw.trim().isEmpty()) return null;
        try {
            URI u = URI.create(raw.trim());
            String s = u.getScheme() == null ? "" : u.getScheme().toLowerCase(Locale.ROOT);
            String h = u.getHost() == null ? "" : u.getHost().toLowerCase(Locale.ROOT);
            if (s.isEmpty() || h.isEmpty()) return null;
            int p = u.getPort();
            int eff = p > 0 ? p : ("https".equals(s) ? 443 : ("http".equals(s) ? 80 : -1));
            return new String[] { h.replace("[", "").replace("]", ""), s + "://" + h + ":" + eff };
        } catch (IllegalArgumentException ignored) { /* 非法 URL 忽略 */ return null; }
    }
}
