package ha.chi.neo.ui.widgets;

import ha.chi.neo.ui.model.LiveStatusModels;
import ha.chi.neo.ui.model.MiniJson;
import ha.chi.neo.ui.model.PermCardBlock;
import ha.chi.neo.ui.model.PermDisplayLabels;
import ha.chi.neo.ui.theme.NativeTheme;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * PermCardBinder 内容键、文案映射与按 (runId, permId) 归属的在途提交状态助手。
 */
public final class PermCardStateHelper {
    private static final Set<String> IN_FLIGHT = Collections.synchronizedSet(new HashSet<>());

    private PermCardStateHelper() {}

    public static String submitKey(String runId, String permId) {
        return (runId == null ? "" : runId) + "|" + (permId == null ? "" : permId);
    }

    public static boolean markSubmitting(String runId, String permId) {
        if (permId == null || permId.isEmpty()) return false;
        return IN_FLIGHT.add(submitKey(runId, permId));
    }

    public static boolean isSubmitting(String runId, String permId) {
        if (permId == null || permId.isEmpty()) return false;
        if (IN_FLIGHT.contains(submitKey(runId, permId))) return true;
        return runId != null && !runId.isEmpty() && IN_FLIGHT.contains(submitKey("", permId));
    }

    public static void clearSubmitting(String runId, String permId) {
        if (permId == null || permId.isEmpty()) return;
        IN_FLIGHT.remove(submitKey(runId, permId));
        IN_FLIGHT.remove(submitKey("", permId));
    }

    public static void clearAllForTest() { IN_FLIGHT.clear(); }

    public static String buildRenderKey(
        PermCardBlock block, LiveStatusModels.PendingPermInfo live, boolean denyOpen, boolean submitting, NativeTheme theme
    ) {
        return theme == null
            ? buildRenderKey(block, live, denyOpen, submitting, "", false, 0f, false, 0, 0)
            : buildRenderKey(block, live, denyOpen, submitting, theme.skin, theme.dark, theme.fontScale, theme.useSerif, theme.accent, System.identityHashCode(theme));
    }

    public static String buildRenderKey(
        PermCardBlock block, LiveStatusModels.PendingPermInfo live, boolean denyOpen, boolean submitting,
        String skin, boolean dark, float fontScale, boolean useSerif, int accent, int themeIdentity
    ) {
        StringBuilder sb = new StringBuilder(192);
        sb.append(block.permId()).append('|').append(block.toolName()).append('|');
        if (live == null) {
            sb.append("basic");
        } else {
            sb.append(live.runId()).append('|').append(live.hasGuard()).append('|')
                .append(live.guardCat()).append('|').append(live.guardWhat()).append('|')
                .append(live.suggestsEdits()).append('|').append(live.answersUnsupported()).append('|');
            List<String> sugs = live.suggestions();
            sb.append(sugs.size()).append('[');
            for (int i = 0; i < sugs.size(); i++) {
                if (i > 0) sb.append('\u001f');
                sb.append(sugs.get(i));
            }
            sb.append("]|");
            List<LiveStatusModels.PermQuestion> qs = live.questions();
            sb.append(qs.size()).append('[');
            for (int i = 0; i < qs.size(); i++) {
                LiveStatusModels.PermQuestion q = qs.get(i);
                if (i > 0) sb.append('\u001e');
                sb.append(q.question()).append(':').append(q.multiSelect())
                    .append(':').append(q.required()).append(':').append(q.hasDefault()).append(':').append(q.defaultValue())
                    .append(':').append(q.description()).append('(');
                List<LiveStatusModels.PermOption> opts = q.options();
                for (int j = 0; j < opts.size(); j++) {
                    LiveStatusModels.PermOption o = opts.get(j);
                    if (j > 0) sb.append('\u001f');
                    sb.append(o.label()).append('=').append(o.description());
                }
                sb.append(')');
            }
            sb.append(']');
        }
        sb.append('|').append(denyOpen).append('|').append(submitting).append('|').append(themeIdentity);
        if (themeIdentity != 0 || (skin != null && !skin.isEmpty())) {
            sb.append('|').append(skin).append('|').append(dark)
                .append('|').append(fontScale).append('|').append(useSerif).append('|').append(accent);
        }
        return sb.toString();
    }

    public static String resolveDecisionLabel(String dec, boolean isPlan, boolean isAsk, String baseTool) {
        if ("UserConfig".equals(baseTool)) {
            if ("allow".equals(dec) || "allow_always".equals(dec)) return NativeTheme.t("✓ 已保留");
            if ("interrupt".equals(dec)) return NativeTheme.t("↩ 已撤销并停止");
            if ("deny".equals(dec) || "no".equals(dec) || "reject".equals(dec)) return NativeTheme.t("↩ 已撤销");
        }
        return switch (dec) {
            case "allow" -> isPlan ? NativeTheme.t("✓ 已批准计划") : isAsk ? NativeTheme.t("✓ 已回答") : NativeTheme.t("✓ 已允许");
            case "allow_always" -> NativeTheme.t("✓ 已允许（始终）");
            case "expired" -> NativeTheme.t("超时");
            case "interrupt" -> NativeTheme.t("✗ 已拒绝并停止");
            case "cancel" -> NativeTheme.t("已撤回");
            case "stopped" -> NativeTheme.t("已停止（这一轮结束了）");
            case "gone" -> NativeTheme.t("已失效");
            default -> isPlan ? NativeTheme.t("↩ 已退回修改") : NativeTheme.t("✗ 已拒绝");
        };
    }

    public static String guardDescription(String cat) {
        if ("userconf".equals(cat)) return NativeTheme.t("非本人改动请选「撤销」（还原配置并结束残留进程，新文件移入隔离目录）；本人改动选「保留」。");
        if ("error".equals(cat)) return NativeTheme.t("安全检查异常，若不确定操作内容建议拒绝。");
        if ("project".equals(cat)) return NativeTheme.t("项目配置将直接运行本地程序；来源不明请选「不加载」（不影响正常对话），允许后变更时再询问。");
        return NativeTheme.t("若非你主动要求，可能是网页或文件中的注入指令，建议拒绝。允许后本轮同类操作不再询问。");
    }

    public static String normalizeBaseTool(String tool) {
        String s = tool == null ? "" : tool.trim();
        if (s.toLowerCase(Locale.ROOT).startsWith("run ")) s = s.substring(4).trim();
        int paren = s.lastIndexOf('(');
        return (paren > 0 && s.endsWith(")")) ? s.substring(0, paren).trim() : s;
    }

    public static boolean isPlanTool(String bt) { return "ExitPlanMode".equals(bt) || "exit_plan_mode".equals(bt); }
    public static boolean isAskTool(String bt) { return "AskUserQuestion".equals(bt) || "ask_question".equals(bt); }
    public static boolean canSubmitAskAnswers(boolean isAsk, LiveStatusModels.PendingPermInfo live) {
        return isAsk && live != null && !live.answersUnsupported();
    }
    public static String askDegradedNotice(LiveStatusModels.PendingPermInfo live) {
        if (live == null || !live.answersUnsupported()) return "";
        return NativeTheme.t("当前 ACP 权限通道不支持回传提问答案，请只确认是否允许调用，或在对话中直接回复。");
    }

    public static String compactArg(String raw) {
        if (raw == null || raw.isEmpty()) return "";
        String s = raw.replaceAll("\\s+", " ").trim();
        return s.length() > 90 ? s.substring(0, 90) : s;
    }

    public static String buildDiffString(String oldS, String newS) {
        StringBuilder b = new StringBuilder();
        if (!oldS.isEmpty()) for (String l : oldS.split("\n", -1)) b.append("- ").append(l).append('\n');
        if (!newS.isEmpty()) {
            String[] nl = newS.split("\n", -1);
            for (int i = 0; i < Math.min(nl.length, 24); i++) b.append("+ ").append(nl[i]).append('\n');
        }
        return b.toString().trim();
    }

    private static final Pattern LEGACY_REL_RE = Pattern.compile("\"rel\"\\s*:\\s*\"([^\"]+)\"");
    private static final Pattern LEGACY_DIR_RE = Pattern.compile("\"dir\"\\s*:\\s*\"([^\"]+)\"");
    private static final Pattern LEGACY_PLAN_RE = Pattern.compile("\"plan\"\\s*:\\s*\"((?:[^\"\\\\]|\\\\.)*)");

    public static String firstStr(Map<String, Object> m, String... keys) {
        for (String k : keys) { String v = MiniJson.str(m, k, ""); if (!v.isEmpty()) return v; }
        return "";
    }

    public static boolean isConfigTool(String baseTool) {
        return "UserConfig".equalsIgnoreCase(baseTool) || "ProjectConfig".equalsIgnoreCase(baseTool);
    }

    public static String displayToolName(String toolName) {
        String bt = normalizeBaseTool(toolName);
        if ("UserConfig".equalsIgnoreCase(bt)) return NativeTheme.t("用户级配置");
        if ("ProjectConfig".equalsIgnoreCase(bt)) return NativeTheme.t("项目配置");
        if ("item/tool/requestUserInput".equalsIgnoreCase(bt) || "requestUserInput".equalsIgnoreCase(bt)) return NativeTheme.t("提问确认");
        if ("mcpServer/elicitation/request".equalsIgnoreCase(bt)) return NativeTheme.t("补充信息");
        if ("item/permissions/requestApproval".equalsIgnoreCase(bt)) return NativeTheme.t("权限申请");
        if (isPlanTool(bt)) return NativeTheme.t("计划审批");
        String lower = bt.toLowerCase(Locale.ROOT);
        if ("applypatch".equals(lower) || "apply_patch".equals(lower) || "filechange".equals(lower)
            || "file_change".equals(lower) || "item/filechange/requestapproval".equals(lower)) return NativeTheme.t("文件修改");
        if (lower.startsWith("mcp:")) {
            String rest = bt.substring(4).trim();
            if (rest.isEmpty()) return NativeTheme.t("MCP 工具");
            int slash = rest.indexOf('/');
            if (slash > 0 && "device".equalsIgnoreCase(rest.substring(0, slash).trim())) {
                String dev = displayDeviceToolName(rest.substring(slash + 1));
                if (!dev.isEmpty()) return dev;
            }
            return "MCP · " + rest;
        }
        return toolName == null ? "" : toolName;
    }

    public static boolean looksLikeJsonBlob(String raw) {
        if (raw == null) return false;
        String t = raw.trim();
        if (t.isEmpty()) return false;
        if (t.startsWith("{")) {
            char c = firstNonWsAfter(t, 1);
            return c == '"' || c == '}' || c == '\0';
        }
        if (t.startsWith("[")) {
            char c = firstNonWsAfter(t, 1);
            return c == '{' || c == '"' || c == ']' || c == '[';
        }
        return false;
    }

    public static String formatPlanPreview(String rawDetail, String summary) {
        String raw = rawDetail == null ? "" : rawDetail.trim();
        String sum = summary == null ? "" : summary.trim();
        if (raw.isEmpty()) return looksLikeJsonBlob(sum) ? extractPlanFromJson(sum) : sum;
        if (looksLikeJsonBlob(raw)) {
            String plan = extractPlanFromJson(raw);
            if (!plan.isEmpty()) return plan;
            return looksLikeJsonBlob(sum) ? extractPlanFromJson(sum) : sum;
        }
        return raw;
    }

    public static String formatResolvedArg(String baseTool, String summary, String detail) {
        String sum = summary == null ? "" : summary.trim();
        String det = detail == null ? "" : detail.trim();
        if (!sum.isEmpty() && !looksLikeJsonBlob(sum)) return compactArg(sum);
        String candidate = looksLikeJsonBlob(sum) ? sum : (looksLikeJsonBlob(det) ? det : "");
        if (isConfigTool(baseTool)) {
            if (!candidate.isEmpty()) {
                try {
                    Map<String, Object> m = MiniJson.asObj(MiniJson.parse(candidate));
                    String formatted = formatConfigSummary(baseTool, m);
                    if (!formatted.isEmpty()) return compactArg(formatted);
                } catch (RuntimeException ignored) { /* 历史截断 JSON 退回正则抽取路径，不展示原始 JSON */ }
                String extracted = extractLegacyConfigPath(baseTool, candidate);
                if (!extracted.isEmpty()) return compactArg(extracted);
                return "";
            }
            return (!det.isEmpty() && !looksLikeJsonBlob(det)) ? compactArg(det) : "";
        }
        if (!candidate.isEmpty()) {
            String parsedSum = extractSummaryFromJson(baseTool, candidate);
            if (!parsedSum.isEmpty()) return compactArg(parsedSum);
            return "";
        }
        return (!det.isEmpty() && !looksLikeJsonBlob(det)) ? compactArg(det) : "";
    }

    private static char firstNonWsAfter(String s, int from) {
        for (int i = from; i < s.length(); i++) {
            char c = s.charAt(i);
            if (!Character.isWhitespace(c)) return c;
        }
        return '\0';
    }

    private static String extractPlanFromJson(String json) {
        try {
            Map<String, Object> m = MiniJson.asObj(MiniJson.parse(json));
            String p = firstStr(m, "plan", "Plan").trim();
            if (!p.isEmpty()) return p;
        } catch (RuntimeException ignored) { /* 截断计划 JSON 退回正则抽取正文 */ }
        Matcher mp = LEGACY_PLAN_RE.matcher(json);
        if (!mp.find()) return "";
        return unescapeJsonFragment(mp.group(1)).trim();
    }

    private static String unescapeJsonFragment(String s) {
        if (s == null || s.indexOf('\\') < 0) return s == null ? "" : s;
        StringBuilder out = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '\\' && i + 1 < s.length()) {
                char n = s.charAt(++i);
                if (n == 'n') out.append('\n');
                else if (n == 'r') out.append('\r');
                else if (n == 't') out.append('\t');
                else out.append(n);
            } else {
                out.append(c);
            }
        }
        return out.toString();
    }

    private static String extractSummaryFromJson(String baseTool, String json) {
        if (isPlanTool(baseTool)) {
            return firstNonEmptyLine(extractPlanFromJson(json));
        }
        Map<String, Object> m;
        try { m = MiniJson.asObj(MiniJson.parse(json)); }
        catch (RuntimeException ignored) { /* 截断非配置 JSON 禁止回显原串 */ return ""; }
        if (m.isEmpty()) return "";
        String plan = firstStr(m, "plan", "Plan");
        if (!plan.isEmpty()) return firstNonEmptyLine(plan);
        List<Object> qs = MiniJson.asArr(m.get("questions"));
        if (!qs.isEmpty()) {
            Object q0 = qs.get(0);
            String qt = q0 instanceof Map<?, ?> ? firstStr(MiniJson.asObj(q0), "question", "header", "prompt")
                : (q0 == null ? "" : String.valueOf(q0).trim());
            if (!qt.isEmpty()) return qs.size() > 1 ? (qt + " (+" + (qs.size() - 1) + ")") : qt;
        }
        List<Object> ch = MiniJson.asArr(m.get("changes"));
        for (Object item : ch) {
            String cp = firstStr(MiniJson.asObj(item), "path", "filePath", "file_path", "rel");
            if (!cp.isEmpty()) return ch.size() > 1 ? (cp + " (+" + (ch.size() - 1) + ")") : cp;
        }
        List<Object> files = MiniJson.asArr(m.get("files"));
        for (Object f : files) {
            if (f instanceof String fs && !fs.trim().isEmpty()) {
                return files.size() > 1 ? (fs.trim() + " (+" + (files.size() - 1) + ")") : fs.trim();
            }
        }
        String direct = firstStr(m, "toolSummary", "command", "CommandLine", "cmd", "Path", "TargetFile",
            "AbsolutePath", "file_path", "path", "grantRoot", "grant_root", "reason", "message", "title",
            "serverName", "server", "url", "Url", "query", "Query", "pattern", "Pattern", "description", "Description");
        if (!direct.isEmpty()) return direct;
        return formatPermissionScope(m.get("permissions"));
    }

    static String formatPermissionScope(Object perms) {
        if (perms instanceof Map<?, ?> pm && !pm.isEmpty()) {
            List<String> keys = new ArrayList<>();
            for (Map.Entry<?, ?> e : pm.entrySet()) {
                if (e.getKey() != null && e.getValue() != null && !Boolean.FALSE.equals(e.getValue())) {
                    keys.add(String.valueOf(e.getKey()));
                }
            }
            return String.join(", ", keys);
        }
        if (perms instanceof List<?> pl && !pl.isEmpty()) {
            List<String> vals = new ArrayList<>();
            for (Object item : pl) if (item != null && !String.valueOf(item).trim().isEmpty()) vals.add(String.valueOf(item).trim());
            return String.join(", ", vals);
        }
        return "";
    }

    private static String firstNonEmptyLine(String raw) {
        if (raw == null || raw.isEmpty()) return "";
        for (String line : raw.split("\\r?\\n", -1)) {
            String t = line.replaceFirst("^#+\\s*", "").trim();
            if (!t.isEmpty()) return t;
        }
        return "";
    }

    public static String formatConfigSummary(String baseTool, Map<String, Object> m) {
        if (m == null || m.isEmpty()) return "";
        if ("UserConfig".equalsIgnoreCase(baseTool)) {
            List<String> parts = new ArrayList<>();
            List<Object> changes = MiniJson.asArr(m.get("changes"));
            String firstRel = "";
            for (Object item : changes) {
                String rel = MiniJson.str(MiniJson.asObj(item), "rel", "").trim();
                if (!rel.isEmpty()) { firstRel = rel; break; }
            }
            if (!firstRel.isEmpty()) {
                String p = formatHomeRel(firstRel);
                parts.add(changes.size() > 1 ? (p + " (+" + (changes.size() - 1) + ")") : p);
            }
            List<Object> procs = MiniJson.asArr(m.get("procs"));
            if (!procs.isEmpty()) parts.add(NativeTheme.f("{0} 个后台进程", procs.size()));
            return String.join(" · ", parts);
        }
        if ("ProjectConfig".equalsIgnoreCase(baseTool)) {
            String dir = MiniJson.str(m, "dir", "").trim();
            List<Object> risks = MiniJson.asArr(m.get("risks"));
            String rTxt = risks.isEmpty() ? "" : NativeTheme.f("{0} 项风险", risks.size());
            if (!dir.isEmpty() && !rTxt.isEmpty()) return dir + " · " + rTxt;
            return !dir.isEmpty() ? dir : rTxt;
        }
        return "";
    }

    public static String formatConfigPreview(String baseTool, Map<String, Object> m) {
        if (m == null || m.isEmpty()) return "";
        StringBuilder sb = new StringBuilder();
        if ("UserConfig".equalsIgnoreCase(baseTool)) {
            List<Object> changes = MiniJson.asArr(m.get("changes"));
            for (int i = 0; i < Math.min(changes.size(), 16); i++) {
                Map<String, Object> ch = MiniJson.asObj(changes.get(i));
                String rel = MiniJson.str(ch, "rel", "").trim();
                String kind = MiniJson.str(ch, "kind", "").trim().toLowerCase(Locale.ROOT);
                String preview = MiniJson.str(ch, "preview", "").trim();
                if (rel.isEmpty()) continue;
                if (sb.length() > 0) sb.append('\n');
                String prefix = "added".equals(kind) ? "+ " : "removed".equals(kind) ? "- "
                    : "changed".equals(kind) ? "~ " : "transient".equals(kind) ? "! " : "";
                sb.append(prefix).append(formatHomeRel(rel));
                if (!preview.isEmpty()) appendPreviewSnippet(sb, preview);
            }
            List<Object> procs = MiniJson.asArr(m.get("procs"));
            if (!procs.isEmpty()) {
                if (sb.length() > 0) sb.append('\n');
                sb.append(NativeTheme.f("{0} 个后台进程", procs.size()));
                for (int i = 0; i < Math.min(procs.size(), 8); i++) {
                    Map<String, Object> pr = MiniJson.asObj(procs.get(i));
                    long pidNum = MiniJson.numLong(pr, "pid", 0L);
                    String pid = pidNum > 0L ? String.valueOf(pidNum) : MiniJson.str(pr, "pid", "").trim();
                    String cmd = MiniJson.str(pr, "cmd", "").trim();
                    if (cmd.length() > 120) cmd = cmd.substring(0, 119) + "…";
                    sb.append("\n  ").append(pid.isEmpty() ? "" : ("PID " + pid + " · ")).append(cmd);
                }
            }
            return sb.length() > 0 ? sb.toString() : formatConfigSummary(baseTool, m);
        }
        if ("ProjectConfig".equalsIgnoreCase(baseTool)) {
            String dir = MiniJson.str(m, "dir", "").trim();
            if (!dir.isEmpty()) sb.append(dir);
            List<Object> risks = MiniJson.asArr(m.get("risks"));
            for (int i = 0; i < Math.min(risks.size(), 16); i++) {
                Object ri = risks.get(i);
                String r;
                if (ri instanceof Map<?, ?>) {
                    Map<String, Object> rm = MiniJson.asObj(ri);
                    String rKind = MiniJson.str(rm, "kind", "").trim();
                    String rRel = MiniJson.str(rm, "rel", MiniJson.str(rm, "path", "")).trim();
                    String rMsg = MiniJson.str(rm, "reason", MiniJson.str(rm, "message", "")).trim();
                    r = !rRel.isEmpty() ? (rKind.isEmpty() ? rRel : (rKind + ": " + rRel)) : (!rMsg.isEmpty() ? rMsg : rKind);
                } else {
                    r = ri == null ? "" : String.valueOf(ri).trim();
                }
                if (r.isEmpty()) continue;
                if (sb.length() > 0) sb.append('\n');
                sb.append("• ").append(r);
            }
            return sb.toString();
        }
        return "";
    }

    public static String formatConfigDetailText(String baseTool, String rawDetail, Map<String, Object> parsed) {
        if (!isConfigTool(baseTool)) return rawDetail == null ? "" : rawDetail.trim();
        Map<String, Object> m = parsed;
        String raw = rawDetail == null ? "" : rawDetail.trim();
        if ((m == null || m.isEmpty()) && raw.startsWith("{")) {
            try { m = MiniJson.asObj(MiniJson.parse(raw)); }
            catch (RuntimeException ignored) { /* 截断 JSON 退回 formatResolvedArg 抽取摘要 */ }
        }
        if (m != null && !m.isEmpty()) {
            String pretty = formatConfigPreview(baseTool, m);
            if (!pretty.isEmpty()) return pretty;
        }
        return formatResolvedArg(baseTool, "", raw);
    }

    private static String formatHomeRel(String rel) {
        if (rel.startsWith("~/") || rel.startsWith("/") || rel.startsWith("…")) return rel;
        return "~/" + rel;
    }

    private static void appendPreviewSnippet(StringBuilder sb, String preview) {
        int added = 0;
        for (String line : preview.split("\n", -1)) {
            String t = line.trim();
            if (t.isEmpty()) continue;
            if (t.length() > 120) t = t.substring(0, 119) + "…";
            sb.append("\n  ").append(t);
            if (++added >= 2) break;
        }
    }

    private static String extractLegacyConfigPath(String baseTool, String raw) {
        if ("UserConfig".equalsIgnoreCase(baseTool)) {
            Matcher mr = LEGACY_REL_RE.matcher(raw);
            if (mr.find()) return formatHomeRel(mr.group(1));
        } else if ("ProjectConfig".equalsIgnoreCase(baseTool)) {
            Matcher md = LEGACY_DIR_RE.matcher(raw);
            if (md.find()) return md.group(1);
        }
        return "";
    }

    static String displayDeviceToolName(String tool) {
        String key = PermDisplayLabels.deviceToolLabelKey(tool);
        return key.isEmpty() ? "" : NativeTheme.t(key);
    }

    static String formatGuardSummary(String risk, String cat, String what) {
        String r = risk == null ? "" : risk.trim(), c = cat == null ? "" : cat.trim(), w = what == null ? "" : what.trim();
        String hit = PermDisplayLabels.translateGuardFromTextKey(w);
        if (!hit.isEmpty()) return NativeTheme.t(hit);
        String wClean = w.toUpperCase(Locale.ROOT).startsWith("CC_GUARD:") ? w.substring(9).trim() : w;
        boolean isSecret = c.toLowerCase(Locale.ROOT).startsWith("secret:") || wClean.toLowerCase(Locale.ROOT).startsWith("secret:");
        if (isSecret) {
            String base = NativeTheme.t("访问密钥或凭据");
            String target = wClean.toLowerCase(Locale.ROOT).startsWith("secret:") ? wClean.substring(7).trim() : wClean;
            if (!isCleanGuardTarget(target)) return base;
            return !r.isEmpty() ? (r + " · " + base + "（" + target + "）") : (base + "（" + target + "）");
        }
        hit = PermDisplayLabels.translateGuardFromTextKey(c);
        if (!hit.isEmpty()) return NativeTheme.t(hit);
        String core = !w.isEmpty() ? w : c;
        return (!r.isEmpty() && !core.isEmpty()) ? (r + " · " + core) : (!core.isEmpty() ? core : r);
    }

    private static boolean isCleanGuardTarget(String s) {
        if (s == null || s.isEmpty() || s.length() > 48 || s.endsWith("...") || s.endsWith("…")) return false;
        for (int i = 0; i < s.length(); i++) {
            char ch = s.charAt(i);
            if (Character.isWhitespace(ch) || "\"'`;|&<>()$!".indexOf(ch) >= 0) return false;
        }
        return true;
    }
}
