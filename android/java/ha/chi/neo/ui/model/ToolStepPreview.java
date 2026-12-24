package ha.chi.neo.ui.model;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * 纯 JVM 工具步骤预览解析器（零 android.* 依赖）：
 * 单次 JSON 解析产出 update_steps/TodoWrite 清单或 edit/write 行级 diff 与剩余参数，
 * 并统一工具名归一化、摘要回退与缓存可缓存性判定。
 */
public final class ToolStepPreview {
    public record StepItem(String status, String title) {}
    public record ParsedSteps(List<StepItem> items, int done, int total, String restJson) {}
    public record DiffLine(String kind, String text) {}
    public record ParsedDiff(List<DiffLine> lines, String restJson) {}

    public record Decoded(ParsedSteps steps, ParsedDiff diff, String remainingInput) {
        public Decoded {
            remainingInput = remainingInput == null ? "" : remainingInput;
        }

        public boolean hasSteps() { return steps != null; }
        public boolean hasDiff() { return diff != null; }
        public boolean isRich() { return steps != null || diff != null; }
    }

    public static final int DIFF_MAX_LINES = 80;
    public static final int DIFF_MAX_EDITS = 20;

    private static final String[] OLD_KEYS = { "old_string", "TargetContent", "Target" };
    private static final String[] NEW_KEYS = { "new_string", "ReplacementContent", "Replacement" };
    private static final String[] BODY_KEYS = { "Content", "CodeContent", "content" };

    private ToolStepPreview() {}

    /** 统一工具名归一化：剥离 run / default_api: 前缀与尾部括号说明并转小写。 */
    public static String baseToolKey(String name) {
        if (name == null) return "";
        String s = name.trim();
        if (s.regionMatches(true, 0, "run ", 0, 4)) s = s.substring(4).trim();
        if (s.regionMatches(true, 0, "default_api:", 0, 12)) s = s.substring(12).trim();
        int paren = s.lastIndexOf(" (");
        if (paren > 0 && s.endsWith(")")) s = s.substring(0, paren).trim();
        return s.toLowerCase(Locale.ROOT);
    }

    public static boolean isStepsTool(String toolName) {
        return isStepsToolKey(baseToolKey(toolName));
    }

    public static boolean isEditTool(String toolName) {
        return isEditToolKey(baseToolKey(toolName));
    }

    /** 摘要展示是否依赖 inputPreview（空摘要或步骤工具原始/截断 JSON 摘要），用于阻止不完备缓存键串值。 */
    public static boolean needsInputForSummary(String toolName, String rawSummary) {
        if (rawSummary == null || rawSummary.isEmpty()) return true;
        return isStepsTool(toolName) && rawSummary.trim().startsWith("{");
    }

    /** 单次解析输入 JSON：先步骤清单、后编辑对比；普通文本/截断 JSON/空输入零异常回退原文。 */
    public static Decoded decode(String toolName, String inputJson) {
        if (inputJson == null || inputJson.isEmpty()) return new Decoded(null, null, "");
        String trimmed = inputJson.trim();
        if (!trimmed.startsWith("{")) return new Decoded(null, null, inputJson);
        Map<String, Object> obj = parseObjectOnce(trimmed);
        if (obj.isEmpty()) return new Decoded(null, null, inputJson);
        String bn = baseToolKey(toolName);
        ParsedSteps ps = parseStepsFromObj(bn, obj);
        if (ps != null) return new Decoded(ps, null, ps.restJson());
        ParsedDiff pd = parseEditDiffFromObj(bn, obj);
        if (pd != null) return new Decoded(null, pd, pd.restJson());
        return new Decoded(null, null, inputJson);
    }

    /** 解析 update_steps / TodoWrite 步骤数组；非步骤工具或解析失败返回 null。 */
    public static ParsedSteps parseSteps(String toolName, String inputJson) {
        if (inputJson == null || inputJson.isEmpty()) return null;
        String trimmed = inputJson.trim();
        if (!trimmed.startsWith("{")) return null;
        Map<String, Object> obj = parseObjectOnce(trimmed);
        return obj.isEmpty() ? null : parseStepsFromObj(baseToolKey(toolName), obj);
    }

    /** 解析 edit_file / write_file 红绿行级改动对比（支持 edits / ReplacementChunks / Content）。 */
    public static ParsedDiff parseEditDiff(String toolName, String inputJson) {
        if (inputJson == null || inputJson.isEmpty()) return null;
        String bn = baseToolKey(toolName);
        if (!isEditToolKey(bn)) return null;
        String trimmed = inputJson.trim();
        if (!trimmed.startsWith("{")) return null;
        Map<String, Object> obj = parseObjectOnce(trimmed);
        return obj.isEmpty() ? null : parseEditDiffFromObj(bn, obj);
    }

    /** 历史旧数据若把 update_steps/TodoWrite 摘要落成原始 JSON 或为空，按 inputJson 兜底还原 done/total。 */
    public static String summarizeStepsFallback(String toolName, String rawSummary, String inputJson) {
        if (!isStepsTool(toolName)) return rawSummary;
        if (rawSummary != null && !rawSummary.isEmpty() && !rawSummary.trim().startsWith("{")) {
            return rawSummary;
        }
        ParsedSteps ps = parseSteps(toolName, inputJson);
        if (ps != null) return ps.done() + "/" + ps.total();
        if (rawSummary != null && rawSummary.trim().startsWith("{")) {
            ParsedSteps fromSum = parseSteps(toolName, rawSummary);
            if (fromSum != null) return fromSum.done() + "/" + fromSum.total();
        }
        return rawSummary == null ? "" : rawSummary;
    }

    /** 解析步骤头未缩短前的参数摘要（先取 summary，空则取 inputPreview 首行，再走步骤完成数兜底）。 */
    public static String resolveSummaryArg(String toolName, String rawSummary, String inputPreview) {
        String base = (rawSummary != null && !rawSummary.isEmpty()) ? rawSummary : firstLine(inputPreview);
        String out = summarizeStepsFallback(toolName, base, inputPreview);
        return out == null ? "" : out;
    }

    public static String firstLine(String raw) {
        if (raw == null || raw.isEmpty()) return "";
        int nl = raw.indexOf('\n');
        return (nl >= 0 ? raw.substring(0, nl) : raw).trim();
    }

    private static Map<String, Object> parseObjectOnce(String trimmed) {
        try {
            return MiniJson.asObj(MiniJson.parse(trimmed));
        } catch (Exception ignored) {
            /* 截断或非合法 JSON 预览回退普通文本展示 */
            return Map.of();
        }
    }

    private static ParsedSteps parseStepsFromObj(String bn, Map<String, Object> obj) {
        boolean isSteps = isStepsToolKey(bn);
        String key = null;
        if (obj.get("steps") instanceof List<?>) key = "steps";
        else if (obj.get("Steps") instanceof List<?>) key = "Steps";
        else if (obj.get("todos") instanceof List<?>) key = "todos";
        if (key == null || (!isSteps && !"steps".equals(key) && !"todos".equals(key))) return null;

        List<Object> raw = MiniJson.asArr(obj.get(key));
        List<StepItem> items = new ArrayList<>(raw.size());
        int done = 0;
        for (Object x : raw) {
            Map<String, Object> m = MiniJson.asObj(x);
            if (m.isEmpty()) continue;
            String title = firstNonEmpty(
                MiniJson.str(m, "title", ""),
                MiniJson.str(m, "Title", ""),
                MiniJson.str(m, "content", ""),
                MiniJson.str(m, "activeForm", "")
            ).trim();
            if (title.isEmpty()) continue;
            String st = firstNonEmpty(MiniJson.str(m, "status", ""), MiniJson.str(m, "Status", "pending"))
                .toLowerCase(Locale.ROOT);
            String norm = switch (st) {
                case "done", "completed" -> "done";
                case "in_progress", "running" -> "in_progress";
                case "failed", "error" -> "failed";
                case "skipped", "cancelled" -> "skipped";
                default -> "pending";
            };
            if ("done".equals(norm)) done++;
            items.add(new StepItem(norm, title));
        }
        if (items.isEmpty()) return null;
        Map<String, Object> rest = new LinkedHashMap<>();
        for (Map.Entry<String, Object> e : obj.entrySet()) {
            if (!key.equals(e.getKey())) rest.put(e.getKey(), e.getValue());
        }
        return new ParsedSteps(List.copyOf(items), done, items.size(), prettyRestJson(rest));
    }

    private static ParsedDiff parseEditDiffFromObj(String bn, Map<String, Object> obj) {
        if (!isEditToolKey(bn)) return null;
        String listKey = obj.get("edits") instanceof List<?> ? "edits"
            : (obj.get("ReplacementChunks") instanceof List<?> ? "ReplacementChunks" : "");
        List<Map<String, Object>> chunks = new ArrayList<>();
        if (!listKey.isEmpty()) {
            for (Object it : MiniJson.asArr(obj.get(listKey))) {
                Map<String, Object> m = MiniJson.asObj(it);
                if (!m.isEmpty()) chunks.add(m);
            }
        } else {
            chunks.add(obj);
        }

        List<String[]> pairs = new ArrayList<>();
        Set<String> usedKeys = new LinkedHashSet<>();
        int lim = Math.min(chunks.size(), DIFF_MAX_EDITS);
        for (int i = 0; i < lim; i++) {
            Map<String, Object> e = chunks.get(i);
            String[] o = pickKeyVal(e, OLD_KEYS);
            String[] n = pickKeyVal(e, NEW_KEYS);
            if (o != null && n != null) {
                pairs.add(new String[] { o[1], n[1] });
                if (listKey.isEmpty()) {
                    usedKeys.add(o[0]);
                    usedKeys.add(n[0]);
                }
            }
        }
        if (!pairs.isEmpty() && !listKey.isEmpty() && chunks.size() <= DIFF_MAX_EDITS) {
            usedKeys.add(listKey);
        }
        if (pairs.isEmpty()) {
            String[] body = pickKeyVal(obj, BODY_KEYS);
            if (body != null) {
                pairs.add(new String[] { "", body[1] });
                usedKeys.add(body[0]);
            }
        }
        if (pairs.isEmpty()) return null;

        List<DiffLine> allLines = new ArrayList<>();
        for (int pi = 0; pi < pairs.size(); pi++) {
            if (pi > 0) allLines.add(new DiffLine("gap", "⋯"));
            appendLineDiff(allLines, pairs.get(pi)[0], pairs.get(pi)[1]);
        }
        if (allLines.isEmpty()) return null;

        Map<String, Object> rest = new LinkedHashMap<>();
        for (Map.Entry<String, Object> e : obj.entrySet()) {
            if (!usedKeys.contains(e.getKey())) rest.put(e.getKey(), e.getValue());
        }
        return new ParsedDiff(List.copyOf(allLines), prettyRestJson(rest));
    }

    private static void appendLineDiff(List<DiffLine> out, String oldS, String newS) {
        String[] a = (oldS == null || oldS.isEmpty()) ? new String[0] : oldS.split("\n", -1);
        String[] b = (newS == null || newS.isEmpty()) ? new String[0] : newS.split("\n", -1);
        int p = 0;
        while (p < a.length && p < b.length && a[p].equals(b[p])) p++;
        int s = 0;
        while (s < a.length - p && s < b.length - p && a[a.length - 1 - s].equals(b[b.length - 1 - s])) s++;
        if (p > 3) out.add(new DiffLine("gap", "⋯"));
        for (int i = Math.max(0, p - 3); i < p; i++) out.add(new DiffLine("ctx", a[i]));
        int delLen = a.length - s - p;
        int addLen = b.length - s - p;
        int delCap = (delLen + addLen <= DIFF_MAX_LINES) ? delLen : Math.max(DIFF_MAX_LINES / 2, DIFF_MAX_LINES - addLen);
        int addCap = DIFF_MAX_LINES - Math.min(delLen, delCap);
        for (int i = 0; i < Math.min(delLen, delCap); i++) out.add(new DiffLine("del", a[p + i]));
        if (delLen > delCap) out.add(new DiffLine("gap", "⋯ -" + (delLen - delCap)));
        for (int i = 0; i < Math.min(addLen, addCap); i++) out.add(new DiffLine("add", b[p + i]));
        if (addLen > addCap) out.add(new DiffLine("gap", "⋯ +" + (addLen - addCap)));
        for (int i = 0; i < Math.min(s, 3); i++) out.add(new DiffLine("ctx", a[a.length - s + i]));
        if (s > 3) out.add(new DiffLine("gap", "⋯"));
    }

    private static String[] pickKeyVal(Map<String, Object> obj, String[] keys) {
        for (String k : keys) {
            Object v = obj.get(k);
            if (v instanceof String s) return new String[] { k, s };
        }
        return null;
    }

    private static boolean isStepsToolKey(String bn) {
        return "update_steps".equals(bn) || "todowrite".equals(bn);
    }

    private static boolean isEditToolKey(String bn) {
        return switch (bn) {
            case "edit", "multiedit", "write", "edit_file", "write_file", "write_to_file",
                 "replace_file_content", "multi_replace_file_content" -> true;
            default -> false;
        };
    }

    private static String firstNonEmpty(String... xs) {
        for (String s : xs) if (s != null && !s.isEmpty()) return s;
        return "";
    }

    private static String prettyRestJson(Map<String, Object> rest) {
        if (rest.isEmpty()) return "";
        StringBuilder sb = new StringBuilder("{\n");
        int i = 0;
        for (Map.Entry<String, Object> e : rest.entrySet()) {
            if (i++ > 0) sb.append(",\n");
            sb.append("  ").append(JsonWriter.quote(e.getKey())).append(": ").append(JsonWriter.stringify(e.getValue()));
        }
        sb.append("\n}");
        return sb.toString();
    }
}
