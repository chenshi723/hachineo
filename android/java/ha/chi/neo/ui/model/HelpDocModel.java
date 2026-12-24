package ha.chi.neo.ui.model;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 纯 JVM 帮助文档解析与目录滚动定位模型（零 android.* / androidx.* / org.json.* 依赖）。
 * 对应 gateway/web/app/15-pages.js：语言回落、分节、快速上手步骤卡、顶栏图例、已知问题折叠卡与交流群常量。
 */
public final class HelpDocModel {
    public static final String COMMUNITY_QQ = "1137344968";
    public static final String COMMUNITY_REPO = "https://github.com/chenshi723/hachineo";
    public static final String CODEX_COMMUNITY_REPO = "https://github.com/chenshi723/codnexture";
    public static final String COMMUNITY_DISCUSSIONS = COMMUNITY_REPO + "/discussions";
    public static final String COMMUNITY_CHECKIN = COMMUNITY_DISCUSSIONS + "/6";
    public static final String COMMUNITY_ISSUES = COMMUNITY_REPO + "/issues";
    public static final String QQ_QR_ASSET = "app/web/qq-group.jpg";
    public static final String COMMUNITY_SECTION_ID = "community";

    public enum PartKind { MARKDOWN, STEPS, LEGEND, ISSUES }

    public record StepItem(int number, String title, String description) {
        public StepItem { title = nn(title); description = nn(description); }
    }
    public record LegendItem(String symbol, String iconName, String title, String description) {
        public LegendItem { symbol = nn(symbol); iconName = nn(iconName); title = nn(title); description = nn(description); }
    }
    public record IssueItem(String status, String statusKind, String vendor, String title, String bodyMarkdown) {
        public IssueItem {
            status = nn(status); statusKind = statusKind == null ? "neutral" : statusKind;
            vendor = nn(vendor); title = nn(title); bodyMarkdown = nn(bodyMarkdown);
        }
    }
    public record SectionPart(PartKind kind, String markdown, List<StepItem> steps, List<LegendItem> legend, List<IssueItem> issues) {
        public SectionPart {
            kind = kind == null ? PartKind.MARKDOWN : kind; markdown = nn(markdown);
            steps = copy(steps); legend = copy(legend); issues = copy(issues);
        }
    }
    public record HelpSection(
        String id, String slug, String title, String markdown, List<String> subsections, List<SectionPart> parts, String searchText
    ) {
        public HelpSection {
            id = nn(id); slug = nn(slug); title = nn(title); markdown = nn(markdown);
            subsections = copy(subsections); parts = copy(parts); searchText = nn(searchText);
        }
    }
    public record HelpDoc(String lang, String title, String introMarkdown, List<HelpSection> sections) {
        public HelpDoc { lang = lang == null ? "en" : lang; title = nn(title); introMarkdown = nn(introMarkdown); sections = copy(sections); }
    }

    private HelpDocModel() {}

    /** 选择 APK 内置的帮助正文语言（覆盖 10 种界面语言）；未支持的语言回落英文。 */
    public static String pickDocLang(String appLang) {
        if (appLang == null || appLang.isBlank()) return "zh";
        String n = appLang.trim().toLowerCase(Locale.ROOT).replace('_', '-');
        if (n.equals("zh-hant") || n.startsWith("zh-hant-") || n.matches("zh-(tw|hk|mo)(-.*)?")) return "zh-Hant";
        String primary = n.split("-", 2)[0];
        return switch (primary) {
            case "zh", "fr", "es", "ru", "ar", "ja", "ko", "id" -> primary;
            case "in" -> "id";
            default -> "en";
        };
    }

    public static String helpAssetPath(String appLang) { return "app/web/help/" + pickDocLang(appLang) + ".md"; }
    public static String communityRepo(boolean isCodex) { return isCodex ? CODEX_COMMUNITY_REPO : COMMUNITY_REPO; }
    /** 贡献指南链接（对齐 15-pages.js communityHtml：任意 zh* 用 CONTRIBUTING.zh-CN.md）。 */
    public static String contributingUrl(String appLang) { return contributingUrl(appLang, false); }
    public static String contributingUrl(String appLang, boolean isCodex) {
        boolean zh = appLang == null || appLang.isBlank() || appLang.trim().toLowerCase(Locale.ROOT).startsWith("zh");
        return communityRepo(isCodex) + "/blob/main/" + (zh ? "CONTRIBUTING.zh-CN.md" : "CONTRIBUTING.md");
    }

    /** 顶栏图例字符到原生矢量图标名映射（对应 15-pages.js HELP_TOPBAR）。 */
    public static String topbarIconName(String symbol) {
        if (symbol == null) return "";
        return switch (symbol.trim()) {
            case "☰" -> "ic_menu"; case "📁" -> "ic_folder"; case ">_" -> "ic_term"; case "🌐" -> "ic_tool_web";
            case "‹›" -> "ic_palette"; case "⋯" -> "ic_more_horiz"; case "＋" -> "ic_plus"; case "📎" -> "ic_paperclip";
            default -> "";
        };
    }

    public static HelpDoc parse(String md) { return parse(md, "zh"); }
    public static HelpDoc parse(String md, String lang) {
        String docLang = pickDocLang(lang);
        if (md == null || md.isEmpty()) return new HelpDoc(docLang, "", "", List.of());
        String[] lines = (md.charAt(0) == '\uFEFF' ? md.substring(1) : md).split("\\r\\n|\\n|\\r", -1);
        String docTitle = "", fence = null;
        StringBuilder intro = new StringBuilder();
        List<String> secTitles = new ArrayList<>(); List<List<String>> secBodies = new ArrayList<>(); List<String> curBody = null;
        for (String line : lines) {
            if (fence != null) { if (isClosingFence(line, fence)) fence = null; appendRaw(curBody, intro, line); continue; }
            String f = matchFence(line);
            if (f != null) { fence = f; appendRaw(curBody, intro, line); continue; }
            int lv = headingLevel(line);
            if (lv == 1 && docTitle.isEmpty() && curBody == null) { docTitle = stripHeading(line, 1); continue; }
            if (lv == 2) { secTitles.add(stripHeading(line, 2)); curBody = new ArrayList<>(); secBodies.add(curBody); continue; }
            appendRaw(curBody, intro, line);
        }
        Map<String, Integer> slugCounts = new HashMap<>(); List<HelpSection> sections = new ArrayList<>(secTitles.size());
        for (int i = 0; i < secTitles.size(); i++) {
            String title = secTitles.get(i); List<String> bodyLines = secBodies.get(i);
            String base = slugify(title); int n = slugCounts.merge(base, 1, Integer::sum);
            String rawMd = String.join("\n", bodyLines).trim();
            sections.add(new HelpSection("h" + i, n == 1 ? base : base + "-" + n, title, rawMd,
                extractSubsections(bodyLines), parseSectionParts(bodyLines, i == 0), (title + "\n" + rawMd).toLowerCase(Locale.ROOT)));
        }
        return new HelpDoc(docLang, docTitle, intro.toString().trim(), sections);
    }

    public static List<HelpSection> filterSections(HelpDoc doc, String query) {
        if (doc == null || doc.sections().isEmpty()) return List.of();
        if (query == null || query.isBlank()) return doc.sections();
        String q = query.trim().toLowerCase(Locale.ROOT);
        List<HelpSection> out = new ArrayList<>();
        for (HelpSection sec : doc.sections()) if (sec.searchText().contains(q)) out.add(sec);
        return List.copyOf(out);
    }

    public static int findSectionIndex(List<HelpSection> sections, String anchor) {
        if (sections == null || sections.isEmpty() || anchor == null || anchor.isBlank()) return -1;
        String q = anchor.trim().toLowerCase(Locale.ROOT);
        if (q.startsWith("#")) q = q.substring(1).trim();
        for (int i = 0; i < sections.size(); i++) {
            HelpSection s = sections.get(i);
            if (s.id().equalsIgnoreCase(q) || s.slug().equalsIgnoreCase(q) || s.title().equalsIgnoreCase(q)) return i;
        }
        return -1;
    }

    /** 纯 JVM 滚动高亮定位：返回最后一个 top <= scrollY 的节下标（空数组返回 -1）。 */
    public static int activeSectionIndex(int scrollY, int[] sectionTops) { return activeSectionIndex(scrollY, sectionTops, 0, false); }
    public static int activeSectionIndex(int scrollY, int[] sectionTops, int thresholdPx, boolean atBottom) {
        if (sectionTops == null || sectionTops.length == 0) return -1;
        if (atBottom) return sectionTops.length - 1;
        int limit = scrollY + Math.max(0, thresholdPx), active = 0;
        for (int i = 0; i < sectionTops.length; i++) if (sectionTops[i] <= limit) active = i;
        return active;
    }

    public static String slugify(String title) {
        if (title == null || title.isEmpty()) return "sec";
        StringBuilder sb = new StringBuilder(); boolean dash = false;
        for (int i = 0; i < title.length(); i++) {
            char c = Character.toLowerCase(title.charAt(i));
            if ((c >= 'a' && c <= 'z') || (c >= '0' && c <= '9') || (c >= 0x4E00 && c <= 0x9FFF)) { sb.append(c); dash = false; }
            else if (!dash && sb.length() > 0 && (Character.isWhitespace(c) || c == '-' || c == '_' || c == '/')) { sb.append('-'); dash = true; }
        }
        int len = sb.length(); while (len > 0 && sb.charAt(len - 1) == '-') len--;
        return len == 0 ? "sec" : sb.substring(0, len);
    }

    private static List<SectionPart> parseSectionParts(List<String> lines, boolean allowSteps) {
        List<SectionPart> parts = new ArrayList<>(); StringBuilder mdBuf = new StringBuilder();
        boolean stepsUsed = false; String fence = null;
        for (int i = 0; i < lines.size(); ) {
            String line = lines.get(i), trimmed = line.trim();
            if (fence != null) { if (isClosingFence(line, fence)) fence = null; appendLine(mdBuf, line); i++; continue; }
            String f = matchFence(line);
            if (f != null) { fence = f; appendLine(mdBuf, line); i++; continue; }
            if (i + 2 < lines.size() && looksLikeTable(trimmed) && isTableSep(lines.get(i + 1).trim())) {
                int end = i + 2;
                while (end < lines.size() && looksLikeTable(lines.get(end).trim())) end++;
                List<LegendItem> legend = tryParseLegend(lines, i + 2, end);
                if (!legend.isEmpty()) { flushMd(mdBuf, parts); parts.add(new SectionPart(PartKind.LEGEND, "", List.of(), legend, List.of())); i = end; continue; }
            }
            if (allowSteps && !stepsUsed && matchStep(trimmed) != null) {
                List<StepItem> steps = new ArrayList<>(); int j = i;
                for (StepItem st; j < lines.size() && (st = matchStep(lines.get(j).trim())) != null; j++) steps.add(st);
                if (!steps.isEmpty()) { flushMd(mdBuf, parts); parts.add(new SectionPart(PartKind.STEPS, "", steps, List.of(), List.of())); stepsUsed = true; i = j; continue; }
            }
            IssueItem firstIssue = matchIssue(trimmed);
            if (firstIssue != null) {
                flushMd(mdBuf, parts);
                List<IssueItem> issues = new ArrayList<>(); issues.add(firstIssue); int j = i + 1;
                for (IssueItem nx; j < lines.size() && (nx = matchIssue(lines.get(j).trim())) != null; j++) issues.add(nx);
                parts.add(new SectionPart(PartKind.ISSUES, "", List.of(), List.of(), issues)); i = j; continue;
            }
            appendLine(mdBuf, line); i++;
        }
        flushMd(mdBuf, parts);
        return parts;
    }

    private static List<LegendItem> tryParseLegend(List<String> lines, int start, int end) {
        if (start >= end) return List.of();
        List<LegendItem> out = new ArrayList<>(end - start);
        for (int r = start; r < end; r++) {
            List<String> cells = splitCells(lines.get(r));
            if (cells.size() < 2) return List.of();
            String sym = cells.get(0).trim(), ico = topbarIconName(sym);
            if (ico.isEmpty()) return List.of();
            String raw = cells.get(1).trim(); int c = findColon(raw);
            out.add(new LegendItem(sym, ico, c > 0 ? raw.substring(0, c).trim() : raw, c > 0 ? raw.substring(c + 1).trim() : ""));
        }
        return out;
    }

    private static StepItem matchStep(String t) {
        int d = 0; while (d < t.length() && t.charAt(d) >= '0' && t.charAt(d) <= '9' && d < 3) d++;
        if (d == 0 || d + 1 >= t.length() || t.charAt(d) != '.' || t.charAt(d + 1) != ' ') return null;
        String rest = t.substring(d + 2).trim();
        if (!rest.startsWith("**")) return null;
        int eb = rest.indexOf("**", 2);
        return eb <= 2 ? null : new StepItem(Integer.parseInt(t.substring(0, d)), rest.substring(2, eb).trim(), stripLeadingColon(rest.substring(eb + 2)));
    }

    private static IssueItem matchIssue(String t) {
        if (t.length() < 6 || !(t.startsWith("- ") || t.startsWith("* "))) return null;
        String body = t.substring(2).trim();
        int p1 = body.indexOf('·'), p2 = p1 > 0 ? body.indexOf('·', p1 + 1) : -1;
        if (p1 <= 0 || p2 <= p1 + 1) return null;
        String status = body.substring(0, p1).trim(), vendor = body.substring(p1 + 1, p2).trim(), rest = body.substring(p2 + 1).trim();
        if (!rest.startsWith("**")) return null;
        int eb = rest.indexOf("**", 2);
        if (eb <= 2) return null;
        String detail = stripLeadingColon(rest.substring(eb + 2));
        if (detail.isEmpty()) return null;
        String kind = switch (status.toLowerCase(Locale.ROOT)) {
            case "修好了", "fixed", "corrigé", "resuelto", "исправлено", "أُصلحت", "修正済み", "수정됨", "diperbaiki" -> "ok";
            case "有绕法", "有繞法", "workaround", "contournement", "solución alternativa", "обходное решение", "حل بديل", "回避策あり", "해결 방법 있음", "solusi sementara" -> "acc";
            default -> "neutral";
        };
        return new IssueItem(status, kind, vendor, rest.substring(2, eb).trim(), detail);
    }

    private static List<String> extractSubsections(List<String> lines) {
        List<String> out = new ArrayList<>(); String fence = null;
        for (String line : lines) {
            if (fence != null) { if (isClosingFence(line, fence)) fence = null; continue; }
            String f = matchFence(line); if (f != null) { fence = f; continue; }
            int lv = headingLevel(line);
            if (lv >= 3 && lv <= 4) { String t = stripHeading(line, lv); if (!t.isEmpty()) out.add(t); }
        }
        return out;
    }

    private static String nn(String s) { return s == null ? "" : s; }
    private static <T> List<T> copy(List<T> l) { return l == null || l.isEmpty() ? List.of() : List.copyOf(l); }
    private static void appendRaw(List<String> curBody, StringBuilder intro, String line) { if (curBody != null) curBody.add(line); else appendLine(intro, line); }
    private static void appendLine(StringBuilder sb, String line) { if (sb.length() > 0) sb.append('\n'); sb.append(line); }
    private static void flushMd(StringBuilder buf, List<SectionPart> parts) {
        String s = buf.toString().trim(); buf.setLength(0);
        if (!s.isEmpty()) parts.add(new SectionPart(PartKind.MARKDOWN, s, List.of(), List.of(), List.of()));
    }
    private static String stripLeadingColon(String s) { String t = s.trim(); return !t.isEmpty() && (t.charAt(0) == '：' || t.charAt(0) == ':') ? t.substring(1).trim() : t; }
    private static int findColon(String s) { int a = s.indexOf('：'), b = s.indexOf(':'); return a < 0 ? b : (b < 0 || a < b ? a : b); }
    private static int leadSp(String s) { int i = 0; while (i < s.length() && s.charAt(i) == ' ') i++; return i; }
    private static String matchFence(String l) {
        int sp = leadSp(l); if (sp > 3 || sp >= l.length()) return null;
        char c = l.charAt(sp); if (c != '`' && c != '~') return null;
        int n = 0; while (sp + n < l.length() && l.charAt(sp + n) == c) n++;
        return n >= 3 ? l.substring(sp, sp + n) : null;
    }
    private static boolean isClosingFence(String l, String f) {
        int sp = leadSp(l); if (sp > 3 || sp >= l.length()) return false;
        int n = 0; while (sp + n < l.length() && l.charAt(sp + n) == f.charAt(0)) n++;
        return n >= f.length() && l.substring(sp + n).trim().isEmpty();
    }
    private static int headingLevel(String l) {
        int sp = leadSp(l); if (sp > 3 || sp >= l.length() || l.charAt(sp) != '#') return 0;
        int n = 0; while (sp + n < l.length() && l.charAt(sp + n) == '#') n++;
        return (n >= 1 && n <= 6 && sp + n < l.length() && (l.charAt(sp + n) == ' ' || l.charAt(sp + n) == '\t')) ? n : 0;
    }
    private static String stripHeading(String l, int lv) {
        String s = l.substring(leadSp(l) + lv).trim();
        int end = s.length(); while (end > 0 && s.charAt(end - 1) == '#') end--;
        return (end < s.length() && (end == 0 || s.charAt(end - 1) == ' ')) ? s.substring(0, end).trim() : s;
    }
    private static boolean looksLikeTable(String t) { return t.indexOf('|') >= 0 && t.length() >= 2; }
    private static boolean isTableSep(String t) {
        if (t.indexOf('|') < 0 || t.indexOf('-') < 0) return false;
        List<String> cs = splitCells(t); if (cs.isEmpty()) return false;
        for (String c : cs) {
            String s = c.trim(); if (s.isEmpty()) return false;
            int st = s.startsWith(":") ? 1 : 0, en = s.endsWith(":") ? s.length() - 1 : s.length();
            if (en - st < 1) return false;
            for (int i = st; i < en; i++) if (s.charAt(i) != '-') return false;
        }
        return true;
    }
    private static List<String> splitCells(String line) {
        String s = line.trim(); if (s.startsWith("|")) s = s.substring(1);
        if (s.endsWith("|") && !s.endsWith("\\|")) s = s.substring(0, s.length() - 1);
        List<String> out = new ArrayList<>(); StringBuilder cur = new StringBuilder();
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '\\' && i + 1 < s.length() && s.charAt(i + 1) == '|') { cur.append('|'); i++; }
            else if (c == '|') { out.add(cur.toString().trim()); cur.setLength(0); } else cur.append(c);
        }
        out.add(cur.toString().trim()); return out;
    }
}
