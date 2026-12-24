package ha.chi.neo.ui.model;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * 纯 JVM 更新日志数据模型与 MiniJson 解码器（零 android.* / androidx.* / org.json.* 依赖）。
 * 对应 gateway/web/changelog/{zh,en}.json 与 gateway/web/app/15-pages.js 更新日志逻辑。
 */
public final class ChangelogModels {
    public record ReleaseEntry(
        String version,
        String date,
        boolean prerelease,
        String title,
        String summary,
        String markdown,
        String searchText,
        String uniqueKey
    ) {
        public ReleaseEntry {
            version = version == null ? "" : version;
            date = date == null ? "" : date;
            title = title == null ? "" : title;
            summary = summary == null ? "" : summary;
            markdown = markdown == null ? "" : markdown;
            searchText = searchText == null ? "" : searchText;
            uniqueKey = uniqueKey == null ? "" : uniqueKey;
        }

        public ReleaseEntry(
            String version,
            String date,
            boolean prerelease,
            String title,
            String summary,
            String markdown,
            String searchText
        ) {
            this(version, date, prerelease, title, summary, markdown, searchText, "");
        }

        public String displayVersion() {
            return version.isEmpty() ? "" : "v" + version;
        }

        public String stableKey() {
            if (!uniqueKey.isEmpty()) return uniqueKey;
            return !version.isEmpty() ? version : (date + "#" + markdown.hashCode());
        }
    }

    private ChangelogModels() {}

    /** 更新日志正文仅内置 zh / en 两份：仅简体中文选 zh，繁体（zh-Hant）与其他语种回落 en。 */
    public static String pickDocLang(String appLang) {
        return "zh".equals(HelpDocModel.pickDocLang(appLang)) ? "zh" : "en";
    }

    public static String changelogAssetPath(String appLang) {
        return "app/web/changelog/" + pickDocLang(appLang) + ".json";
    }

    /** 容错解析 changelog/{zh,en}.json；输入为空或格式异常时返回空列表。 */
    public static List<ReleaseEntry> parseJson(String rawJson) {
        if (rawJson == null || rawJson.isBlank()) return List.of();
        try {
            return parseJsonOrThrow(rawJson);
        } catch (RuntimeException ignored) {
            /* 容错入口遇到损坏 JSON 时安全返回空列表 */
            return List.of();
        }
    }

    /** 严格解析 changelog/{zh,en}.json；根元素非数组或 JSON 非法时抛出 IllegalArgumentException。 */
    public static List<ReleaseEntry> parseJsonOrThrow(String rawJson) {
        if (rawJson == null || rawJson.isBlank()) {
            throw new IllegalArgumentException("Empty changelog JSON");
        }
        String src = rawJson.charAt(0) == '\uFEFF' ? rawJson.substring(1) : rawJson;
        Object parsed = MiniJson.parse(src);
        if (!(parsed instanceof List<?>)) {
            throw new IllegalArgumentException("Changelog root must be a JSON array");
        }
        List<Object> arr = MiniJson.asArr(parsed);
        if (arr.isEmpty()) return List.of();
        List<ReleaseEntry> out = new ArrayList<>(arr.size());
        Set<String> usedKeys = new HashSet<>(arr.size() * 2);
        int idx = 0;
        for (Object item : arr) {
            Map<String, Object> obj = MiniJson.asObj(item);
            if (obj.isEmpty()) continue;
            String rawVer = MiniJson.str(obj, "v", "");
            if (rawVer.isEmpty()) rawVer = MiniJson.str(obj, "version", "");
            String version = normalizeVersion(rawVer);
            String date = MiniJson.str(obj, "date", "").trim();
            boolean pre = MiniJson.bool(obj, "pre", false) || MiniJson.numInt(obj, "pre", 0) != 0;
            String title = MiniJson.str(obj, "title", "").trim();
            String md = extractMarkdown(obj);
            if (version.isEmpty() && md.isEmpty()) continue;
            String summary = !title.isEmpty() ? title : extractSummary(md);
            String search = buildSearchText(version, date, title, summary, md);
            String baseKey = !version.isEmpty() ? version : (date + "#" + md.hashCode());
            String key = baseKey;
            if (!usedKeys.add(key)) {
                String suffix = date.isEmpty() ? String.valueOf(idx) : (date + "#" + idx);
                key = baseKey + "#" + suffix;
                int salt = 1;
                while (!usedKeys.add(key)) key = baseKey + "#" + suffix + "#" + (salt++);
            }
            out.add(new ReleaseEntry(version, date, pre, title, summary, md, search, key));
            idx++;
        }
        return List.copyOf(out);
    }

    /**
     * 规范化版本号（对齐 WhatsNewDoc.normalizeVersion）：
     * 保留 -beta1 / -rc1 等预发布标签，仅去除前导 v/V、空白、+buildMeta 与末尾 (...) 构建附注。
     */
    public static String normalizeVersion(String raw) {
        if (raw == null) return "";
        String s = raw.trim();
        if (s.isEmpty()) return "";
        if ((s.charAt(0) == 'v' || s.charAt(0) == 'V') && s.length() > 1) {
            s = s.substring(1).trim();
        }
        int cut = s.length();
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '+' || c == '(' || c == ' ' || c == '\t' || c == '\r' || c == '\n') {
                cut = i;
                break;
            }
        }
        return s.substring(0, cut).trim();
    }

    /** 去除预发布后缀的主版本号（如 0.1.17-beta1 → 0.1.17；正式版保持原样）。 */
    public static String baseVersion(String raw) {
        String n = normalizeVersion(raw);
        int dash = n.indexOf('-');
        return dash < 0 ? n : n.substring(0, dash);
    }

    /**
     * 判断某条日志是否为当前安装版本：
     * 1) 完整规范化版本相等（含 -beta/-rc 预发布标签）直接匹配；
     * 2) 仅当日志条目为正式版（无 '-'）且应用为预发布/开发构建（含 '-'）时允许按 baseVersion 回落，
     * 避免将 0.1.17-beta1 与 0.1.17-beta2 混淆或用旧预发布条目匹配正式版应用。
     */
    public static boolean isCurrentVersion(String entryVer, String appVer) {
        String a = normalizeVersion(entryVer);
        String b = normalizeVersion(appVer);
        if (a.isEmpty() || b.isEmpty()) return false;
        if (a.equalsIgnoreCase(b)) return true;
        if (a.indexOf('-') >= 0) return false;
        return b.indexOf('-') >= 0 && a.equalsIgnoreCase(baseVersion(b));
    }

    /**
     * 在完整版本列表中定位当前应用对应的唯一条目 stableKey（对齐 WhatsNew.pick 约定）：
     * 优先精确匹配完整版本号；仅当 appVer 带预发布后缀且列表无该主版本任何预发布条目时回落主版本。
     */
    public static String resolveCurrentEntryKey(List<ReleaseEntry> entries, String appVer) {
        if (entries == null || entries.isEmpty()) return "";
        int idx = findVersionIndex(entries, appVer);
        return idx >= 0 ? entries.get(idx).stableKey() : "";
    }

    /** 按版本号、日期、标题与正文不区分大小写过滤版本列表。 */
    public static List<ReleaseEntry> filterEntries(List<ReleaseEntry> all, String query) {
        if (all == null || all.isEmpty()) return List.of();
        if (query == null || query.isBlank()) return List.copyOf(all);
        String q = query.trim().toLowerCase(Locale.ROOT);
        List<ReleaseEntry> out = new ArrayList<>();
        for (ReleaseEntry e : all) {
            if (e != null && matchesEntry(e, q)) out.add(e);
        }
        return List.copyOf(out);
    }

    public static int findVersionIndex(List<ReleaseEntry> entries, String versionAnchor) {
        if (entries == null || entries.isEmpty() || versionAnchor == null) return -1;
        String raw = versionAnchor.trim();
        if (raw.startsWith("#")) raw = raw.substring(1).trim();
        String target = normalizeVersion(raw);
        if (target.isEmpty()) return -1;
        for (int i = 0; i < entries.size(); i++) {
            ReleaseEntry e = entries.get(i);
            if (e != null && !e.version().isEmpty() && normalizeVersion(e.version()).equalsIgnoreCase(target)) return i;
        }
        int dash = target.indexOf('-');
        if (dash < 0) return -1;
        String base = target.substring(0, dash);
        int baseIdx = -1;
        for (int i = 0; i < entries.size(); i++) {
            ReleaseEntry e = entries.get(i);
            if (e == null || e.version().isEmpty()) continue;
            String ev = normalizeVersion(e.version());
            if (ev.indexOf('-') >= 0 && baseVersion(ev).equalsIgnoreCase(base)) return -1;
            if (baseIdx < 0 && ev.equalsIgnoreCase(base)) baseIdx = i;
        }
        return baseIdx;
    }

    private static boolean matchesEntry(ReleaseEntry e, String q) {
        if (!e.searchText().isEmpty()) return e.searchText().contains(q);
        return buildSearchText(e.version(), e.date(), e.title(), e.summary(), e.markdown()).contains(q);
    }

    private static String extractMarkdown(Map<String, Object> obj) {
        String md = MiniJson.str(obj, "md", "");
        if (md.isEmpty()) md = MiniJson.str(obj, "body", "");
        if (!md.isEmpty()) return md.trim();
        Object itemsObj = obj.get("items");
        if (itemsObj instanceof List<?> items && !items.isEmpty()) {
            StringBuilder sb = new StringBuilder();
            for (Object it : items) {
                if (it instanceof String s && !s.isBlank()) {
                    if (sb.length() > 0) sb.append('\n');
                    sb.append("- ").append(s.trim());
                }
            }
            return sb.toString();
        }
        return "";
    }

    private static String extractSummary(String md) {
        if (md == null || md.isEmpty()) return "";
        String[] lines = md.split("\\r\\n|\\n|\\r", -1);
        StringBuilder sb = new StringBuilder();
        for (String line : lines) {
            String t = line.trim();
            if (t.isEmpty()) {
                if (sb.length() > 0) break;
                continue;
            }
            if (t.startsWith("#") || t.startsWith("```") || t.startsWith(">")) {
                if (sb.length() > 0) break;
                continue;
            }
            if (sb.length() > 0) sb.append(' ');
            sb.append(t);
            if (sb.length() >= 180) break;
        }
        return sb.toString().trim();
    }

    private static String buildSearchText(String version, String date, String title, String summary, String md) {
        StringBuilder sb = new StringBuilder(64 + md.length());
        if (!version.isEmpty()) sb.append('v').append(version).append('\n').append(version).append('\n');
        if (!date.isEmpty()) sb.append(date).append('\n');
        if (!title.isEmpty()) sb.append(title).append('\n');
        if (!summary.isEmpty()) sb.append(summary).append('\n');
        sb.append(md);
        return sb.toString().toLowerCase(Locale.ROOT);
    }
}
