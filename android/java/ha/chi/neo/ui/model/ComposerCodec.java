package ha.chi.neo.ui.model;

import java.io.UnsupportedEncodingException;
import java.net.URLEncoder;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;

/**
 * 纯 JVM 输入框相关 JSON 编解码器（模型清单、会话模型、斜杠命令、文件补全、额度与草稿序列化）。
 */
public final class ComposerCodec {
    private ComposerCodec() {}

    public record FilesPage(String path, String parent, List<ComposerModels.FileEntryItem> entries) {}

    public static ComposerModels.SessionModelInfo parseSessionModel(String json) {
        Map<String, Object> m = MiniJson.asObj(MiniJson.parse(json));
        Map<String, Object> inh = MiniJson.asObj(m.get("inherited"));
        return new ComposerModels.SessionModelInfo(
            MiniJson.str(m, "provider", ""),
            MiniJson.str(m, "model", ""),
            MiniJson.str(m, "defaultModel", ""),
            MiniJson.str(m, "effort", ""),
            firstNonEmpty(m, "effortRun", "effort"),
            MiniJson.bool(m, "own", false),
            MiniJson.str(inh, "provider", ""),
            firstNonEmpty(inh, "model", "defaultModel"),
            firstNonEmpty(inh, "effortRun", "effort")
        );
    }

    private static String firstNonEmpty(Map<String, Object> m, String primary, String fallback) {
        String v = MiniJson.str(m, primary, "");
        return v.trim().isEmpty() ? MiniJson.str(m, fallback, "") : v;
    }

    public static ComposerModels.ModelsCatalog parseModelsCatalog(String json) {
        Map<String, Object> m = MiniJson.asObj(MiniJson.parse(json));
        List<String> effs = new ArrayList<>();
        for (Object o : MiniJson.asArr(m.get("effortLevels"))) {
            if (o != null && !String.valueOf(o).isEmpty()) effs.add(String.valueOf(o));
        }

        List<ComposerModels.ModelItem> models = new ArrayList<>();
        for (Object o : MiniJson.asArr(m.get("models"))) {
            Map<String, Object> mm = MiniJson.asObj(o);
            String id = MiniJson.str(mm, "id", "");
            if (id.isEmpty()) continue;
            boolean img = false;
            for (Object mod : MiniJson.asArr(mm.get("input_modalities"))) {
                if ("image".equals(String.valueOf(mod))) { img = true; break; }
            }
            Map<String, Object> effObj = MiniJson.asObj(mm.get("effort"));
            List<String> itemEffs = new ArrayList<>();
            for (Object lv : MiniJson.asArr(effObj.get("supported_levels"))) {
                if (lv != null && !String.valueOf(lv).trim().isEmpty()) itemEffs.add(String.valueOf(lv).trim());
            }
            String defEff = MiniJson.str(effObj, "default_level", "");
            models.add(new ComposerModels.ModelItem(
                id,
                MiniJson.str(mm, "name", id),
                MiniJson.numInt(mm, "context_window", 0),
                img,
                MiniJson.bool(mm, "configured", false),
                itemEffs,
                defEff
            ));
        }

        List<ComposerModels.ProviderBrief> provs = new ArrayList<>();
        for (Object o : MiniJson.asArr(m.get("providers"))) {
            Map<String, Object> pm = MiniJson.asObj(o);
            String id = MiniJson.str(pm, "id", "");
            if (id.isEmpty()) continue;
            provs.add(new ComposerModels.ProviderBrief(
                id,
                MiniJson.str(pm, "label", id),
                MiniJson.str(pm, "labelEn", ""),
                MiniJson.bool(pm, "usable", false),
                MiniJson.bool(pm, "hidden", false),
                MiniJson.str(pm, "keyMode", ""),
                MiniJson.str(pm, "defaultModel", "")
            ));
        }

        return new ComposerModels.ModelsCatalog(
            MiniJson.str(m, "provider", ""),
            MiniJson.str(m, "current", ""),
            MiniJson.str(m, "defaultModel", ""),
            MiniJson.str(m, "effort", ""),
            MiniJson.bool(m, "nativeModels", false),
            effs,
            models,
            provs,
            MiniJson.numInt(m, "contextWindow", 0),
            MiniJson.numInt(m, "compactLine", 0),
            MiniJson.str(m, "listProvider", "")
        );
    }

    public static List<ComposerModels.SlashCommandItem> parseSlashCommands(String json) {
        Map<String, Object> root = MiniJson.asObj(MiniJson.parse(json));
        List<Object> raw = MiniJson.asArr(root.get("slashCommands"));
        List<ComposerModels.SlashCommandItem> out = new ArrayList<>(raw.size());
        for (Object o : raw) {
            Map<String, Object> m = MiniJson.asObj(o);
            String name = MiniJson.str(m, "name", "");
            if (name.isEmpty()) continue;
            out.add(new ComposerModels.SlashCommandItem(
                name,
                MiniJson.str(m, "cat", ""),
                MiniJson.str(m, "desc", ""),
                MiniJson.str(m, "hint", ""),
                MiniJson.bool(m, "custom", false)
            ));
        }
        return Collections.unmodifiableList(out);
    }

    public static FilesPage parseFilesPage(String json) {
        Map<String, Object> root = MiniJson.asObj(MiniJson.parse(json));
        String curPath = MiniJson.str(root, "path", "");
        String parent = MiniJson.str(root, "parent", "");
        List<ComposerModels.FileEntryItem> entries = new ArrayList<>();
        for (Object o : MiniJson.asArr(root.get("entries"))) {
            Map<String, Object> m = MiniJson.asObj(o);
            String name = MiniJson.str(m, "name", "");
            if (name.isEmpty()) continue;
            entries.add(new ComposerModels.FileEntryItem(
                name,
                MiniJson.bool(m, "dir", false),
                MiniJson.numLong(m, "size", 0L)
            ));
        }
        return new FilesPage(curPath, parent, Collections.unmodifiableList(entries));
    }

    /** 解析 /api/login/status 返回的订阅额度限制或 /api/billing 账本摘要（委托 ComposerQuotaCodec）。 */
    public static ComposerModels.QuotaBrief parseLoginQuota(String json) {
        return ComposerQuotaCodec.parseLoginQuota(json, null);
    }

    public static ComposerModels.QuotaBrief parseLoginQuota(String json, String activeModel) {
        return ComposerQuotaCodec.parseLoginQuota(json, activeModel);
    }

    public static ComposerModels.QuotaBrief parseBillingQuota(String json) {
        return ComposerQuotaCodec.parseBillingQuota(json);
    }

    public static String encodeDraftMap(Map<String, ComposerModels.DraftSlot> drafts) { return ComposerDraftCodec.encodeDraftMap(drafts); }

    public static Map<String, ComposerModels.DraftSlot> decodeDraftMap(String json) { return ComposerDraftCodec.decodeDraftMap(json); }

    public static String buildModelsCatalogPath(
        String sessionId, String browseProvider, Map<String, Object> pendingPin, String pendingProjectId
    ) {
        StringBuilder path = new StringBuilder("/api/models");
        char sep = '?';
        if (sessionId != null && !sessionId.isEmpty()) {
            path.append(sep).append("sid=").append(urlEnc(sessionId)); sep = '&';
        } else {
            if (pendingProjectId != null && !pendingProjectId.isEmpty()) {
                path.append(sep).append("project=").append(urlEnc(pendingProjectId)); sep = '&';
            }
            if (pendingPin != null) {
                if (pendingPin.get("provider") instanceof String p && !p.isEmpty()) {
                    path.append(sep).append("provider=").append(urlEnc(p)); sep = '&';
                }
                if (pendingPin.get("model") instanceof String m) {
                    path.append(sep).append("model=").append(urlEnc(m)); sep = '&';
                }
                if (pendingPin.get("effort") instanceof String e) {
                    path.append(sep).append("effort=").append(urlEnc(e)); sep = '&';
                }
            }
        }
        if (browseProvider != null && !browseProvider.isEmpty()) {
            path.append(sep).append("browse=").append(urlEnc(browseProvider));
        }
        return path.toString();
    }

    private static String urlEnc(String s) {
        try { return URLEncoder.encode(s == null ? "" : s, "UTF-8").replace("+", "%20"); }
        catch (UnsupportedEncodingException e) { throw new IllegalStateException(e); }
    }
}
