package ha.chi.neo.ui.widgets;

import android.text.SpannableStringBuilder;
import android.text.Spanned;
import android.text.SpannedString;
import android.text.style.ForegroundColorSpan;
import android.text.style.RelativeSizeSpan;
import android.view.View;

import ha.chi.neo.ui.model.ToolEntry;
import ha.chi.neo.ui.model.ToolStepPreview;
import ha.chi.neo.ui.theme.NativeTheme;
import ha.chi.neo.ui.theme.ThemeTokens;
import ha.chi.neo.ui.theme.UiCopy;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * ToolStepViewHelper 步骤内容、路径缩短、状态文案、动词与图标映射辅助类。
 */
public final class ToolStepContentFormatter {
    private static final int JSON_HL_MAX_CHARS = 12000;
    private static final int JSON_HL_MAX_TOKENS = 500;
    private static final int HEAD_CACHE_MAX = 128;
    private static final Map<String, CharSequence> HEAD_CACHE = new LinkedHashMap<>(64, 0.75f, true) {
        @Override protected boolean removeEldestEntry(Map.Entry<String, CharSequence> e) { return size() > HEAD_CACHE_MAX; }
    };

    public static void clearCache() { synchronized (HEAD_CACHE) { HEAD_CACHE.clear(); } }

    private ToolStepContentFormatter() {}

    static void bindExpandedBody(
        ToolStepViewHelper.RowViews rv,
        ToolEntry entry,
        NativeTheme theme,
        boolean isThink,
        boolean themeChanged
    ) {
        boolean bodyJustCreated = rv.bodyBox == null;
        rv.ensureBodyViews(theme, isThink);
        boolean styleDirty = themeChanged || bodyJustCreated;
        if (isThink) {
            ToolStepRichBodyHelper.clearRichSection(rv);
            clearInput(rv);
            if (rv.outTopDivider.getVisibility() != View.GONE) rv.outTopDivider.setVisibility(View.GONE);
            if (rv.outLabel.getVisibility() != View.GONE) rv.outLabel.setVisibility(View.GONE);
            String outStr = !entry.outputPreview().isEmpty() ? entry.outputPreview() : entry.summary();
            if (!outStr.isEmpty()) {
                if (!rv.outVisible) {
                    rv.outVisible = true;
                    rv.out.setVisibility(View.VISIBLE);
                }
                if (styleDirty || !outStr.equals(rv.lastOut)) {
                    rv.lastOut = outStr;
                    rv.out.setText(outStr);
                }
                ToolOutputPathSpanHelper.clear(rv.out);
                if (styleDirty || !entry.kind().equals(rv.kind)) {
                    rv.out.setTypeface(theme.uiTypeface);
                    rv.kind = entry.kind();
                }
            } else {
                clearOutput(rv);
            }
            return;
        }

        ToolStepRichBodyHelper.RichBindResult rich = ToolStepRichBodyHelper.bindRichSection(
            rv, entry.name(), entry.inputPreview(), theme, styleDirty);
        String inpStr = rich.remainingInput();

        if (!inpStr.isEmpty()) {
            if (rv.inpLabel.getVisibility() != View.VISIBLE) {
                rv.inpLabel.setText(NativeTheme.t("参数"));
                rv.inpLabel.setVisibility(View.VISIBLE);
            }
            if (!rv.inpVisible) {
                rv.inpVisible = true;
                rv.inp.setVisibility(View.VISIBLE);
            }
            if (styleDirty || !inpStr.equals(rv.lastInp)) {
                rv.lastInp = inpStr;
                rv.inp.setText(highlightJsonIfLooksJson(inpStr, theme));
            }
        } else {
            clearInput(rv);
        }

        String outStr = entry.outputPreview();
        boolean skipStepsOk = rich.hasSteps() && entry.isDone()
            && "ok".equalsIgnoreCase(outStr == null ? "" : outStr.trim());
        if (skipStepsOk) outStr = "";
        if (!outStr.isEmpty()) {
            if (rv.outLabel.getVisibility() != View.VISIBLE) {
                rv.outLabel.setText(NativeTheme.t("结果"));
                rv.outLabel.setVisibility(View.VISIBLE);
            }
            if (!rv.outVisible) {
                rv.outVisible = true;
                rv.out.setVisibility(View.VISIBLE);
            }
            if (styleDirty || !outStr.equals(rv.lastOut)) {
                rv.lastOut = outStr;
                rv.out.setText(formatToolOutput(outStr, theme));
            }
            ToolOutputPathSpanHelper.attach(rv.out, outStr, rv.onLinkClick);
            if (styleDirty || !entry.kind().equals(rv.kind)) {
                rv.out.setTypeface(theme.monoTypeface);
                rv.kind = entry.kind();
            }
        } else {
            clearOutput(rv);
        }
        int richSepVis = (rv.richVisible && (rv.inpVisible || rv.outVisible)) ? View.VISIBLE : View.GONE;
        if (rv.richDivider.getVisibility() != richSepVis) rv.richDivider.setVisibility(richSepVis);
        int sepVis = (rv.inpVisible && rv.outVisible) ? View.VISIBLE : View.GONE;
        if (rv.outTopDivider.getVisibility() != sepVis) rv.outTopDivider.setVisibility(sepVis);
    }

    /** 工具输出着色：JSON 走 JSON 高亮；普通终端输出高亮退出码（绿/红）与绝对文件路径（蓝下划线）。 */
    public static CharSequence formatToolOutput(String raw, NativeTheme theme) {
        if (raw == null || raw.isEmpty() || theme == null) return raw == null ? "" : raw;
        String trimmed = raw.trim();
        if ((trimmed.startsWith("{") && trimmed.endsWith("}"))
            || (trimmed.startsWith("[") && trimmed.endsWith("]"))) {
            return highlightJsonIfLooksJson(raw, theme);
        }
        SpannableStringBuilder sb = new SpannableStringBuilder(raw);
        int len = raw.length();
        int lineStart = 0;
        while (lineStart < len) {
            int nl = raw.indexOf('\n', lineStart);
            int lineEnd = nl >= 0 ? nl : len;
            String line = raw.substring(lineStart, lineEnd);
            String t = line.trim();
            if (t.startsWith("Command exited with code 0")) {
                sb.setSpan(new ForegroundColorSpan(theme.okColor), lineStart, lineEnd, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            } else if (t.startsWith("Command exited with code ")) {
                sb.setSpan(new ForegroundColorSpan(theme.errColor), lineStart, lineEnd, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            } else {
                if (t.startsWith("Error:") || t.startsWith("error:")) {
                    sb.setSpan(new ForegroundColorSpan(theme.errColor), lineStart, lineEnd, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                }
                ToolOutputPathSpanHelper.applySpans(sb, lineStart, lineEnd, raw, theme.tokens.toolColor);
            }
            lineStart = lineEnd + 1;
        }
        return sb;
    }

    private static void clearOutput(ToolStepViewHelper.RowViews rv) {
        if (rv.outLabel.getVisibility() != View.GONE) rv.outLabel.setVisibility(View.GONE);
        if (rv.outVisible) {
            rv.outVisible = false;
            rv.out.setVisibility(View.GONE);
        }
        if (!rv.lastOut.isEmpty()) {
            rv.lastOut = "";
            rv.out.setText("");
        }
        ToolOutputPathSpanHelper.clear(rv.out);
    }

    private static void clearInput(ToolStepViewHelper.RowViews rv) {
        if (rv.inpLabel.getVisibility() != View.GONE) rv.inpLabel.setVisibility(View.GONE);
        if (rv.inpVisible) {
            rv.inpVisible = false;
            rv.inp.setVisibility(View.GONE);
        }
        if (!rv.lastInp.isEmpty()) {
            rv.lastInp = "";
            rv.inp.setText("");
        }
    }

    private static boolean looksJson(String raw) {
        if (raw == null) return false;
        String s = raw.trim();
        int len = s.length();
        if (len < 2 || len > JSON_HL_MAX_CHARS) return false;
        char first = s.charAt(0), last = s.charAt(len - 1);
        return (first == '{' && last == '}') || (first == '[' && last == ']');
    }

    private static CharSequence highlightJsonIfLooksJson(String src, NativeTheme theme) {
        if (!looksJson(src) || theme == null) return src;
        SpannableStringBuilder sb = new SpannableStringBuilder(src);
        int len = src.length();
        int toks = 0;
        int i = 0;
        while (i < len && toks < JSON_HL_MAX_TOKENS) {
            char c = src.charAt(i);
            if (c == '"') {
                int start = i++;
                while (i < len) {
                    char sc = src.charAt(i++);
                    if (sc == '\\' && i < len) i++;
                    else if (sc == '"') break;
                }
                int j = i;
                while (j < len && Character.isWhitespace(src.charAt(j))) j++;
                boolean isKey = j < len && src.charAt(j) == ':';
                sb.setSpan(new ForegroundColorSpan(isKey ? theme.hlAttr : theme.hlString),
                    start, i, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                toks++;
                continue;
            }
            if (c == '{' || c == '}' || c == '[' || c == ']' || c == ',' || c == ':') {
                sb.setSpan(new ForegroundColorSpan(theme.tokens.fg3Decor),
                    i, i + 1, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                toks++;
                i++;
                continue;
            }
            if ((c == '-' && i + 1 < len && Character.isDigit(src.charAt(i + 1))) || Character.isDigit(c)) {
                int start = i;
                if (i == 0 || !isJsonWordChar(src.charAt(i - 1))) {
                    i++;
                    while (i < len) {
                        char nc = src.charAt(i);
                        if (Character.isDigit(nc) || nc == '.' || nc == 'e' || nc == 'E' || nc == '+' || nc == '-') {
                            i++;
                        } else {
                            break;
                        }
                    }
                    if (i >= len || !isJsonWordChar(src.charAt(i))) {
                        sb.setSpan(new ForegroundColorSpan(theme.hlNumber),
                            start, i, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                        toks++;
                    }
                    continue;
                }
            }
            if (c == 't' || c == 'f' || c == 'n') {
                String kw = c == 't' ? "true" : (c == 'f' ? "false" : "null");
                int kwLen = kw.length();
                if (i + kwLen <= len && src.regionMatches(i, kw, 0, kwLen)
                    && (i == 0 || !isJsonWordChar(src.charAt(i - 1)))
                    && (i + kwLen >= len || !isJsonWordChar(src.charAt(i + kwLen)))) {
                    sb.setSpan(new ForegroundColorSpan(theme.hlKeyword),
                        i, i + kwLen, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                    toks++;
                    i += kwLen;
                    continue;
                }
            }
            i++;
        }
        return sb;
    }

    private static boolean isJsonWordChar(char c) {
        return Character.isLetterOrDigit(c) || c == '_';
    }

    public static String statusLabel(String status) {
        if ("running".equals(status)) return NativeTheme.t("在跑");
        if ("background".equals(status)) return "○ " + NativeTheme.t("后台运行");
        if ("interrupted".equals(status)) return NativeTheme.t("中断");
        if ("unknown".equals(status)) return NativeTheme.t("状态未知");
        if ("stopped".equals(status)) return NativeTheme.t("已停止");
        if ("error".equals(status) || "failed".equals(status)) return UiCopy.failed();
        if ("done".equals(status) || "completed".equals(status)) return UiCopy.done();
        if ("cancelled".equals(status)) return UiCopy.cancelled();
        return "";
    }

    public static int statusColor(String status, NativeTheme theme) {
        if ("running".equals(status) || "background".equals(status)) {
            return theme.tokens.rules.runningStatusInk(theme.tokens);
        }
        if ("unknown".equals(status)) return theme.warnColor;
        if ("interrupted".equals(status) || "stopped".equals(status)
            || "error".equals(status) || "failed".equals(status)) {
            return theme.errColor;
        }
        if ("done".equals(status) || "completed".equals(status)) return theme.okColor;
        return theme.fgMuted;
    }

    /** 剥离 cwd（兼容 /data/user/0/ <-> /data/data/ 软链别名）与 home 前缀，尽量保留可读文件名。 */
    public static String shortToolArg(String raw, String cwd) {
        if (raw == null || raw.isEmpty()) return "";
        String s = raw.trim();
        if (!s.startsWith("/")) return s;
        String cleanCwd = trimTrailingSlashes(cwd);
        if (!cleanCwd.isEmpty()) {
            List<String> roots = new ArrayList<>(2);
            addPathWithAlias(roots, cleanCwd);
            for (String r : roots) {
                if (s.equals(r)) return ".";
                if (s.startsWith(r + "/")) return s.substring(r.length() + 1);
                if (s.startsWith(r + ":")) return s.substring(r.length());
            }
            if (cleanCwd.endsWith("/workspace")) {
                String home = cleanCwd.substring(0, cleanCwd.length() - "/workspace".length());
                if (!home.isEmpty() && !"/".equals(home)) {
                    List<String> homes = new ArrayList<>(2);
                    addPathWithAlias(homes, home);
                    for (String h : homes) {
                        if (s.startsWith(h + "/")) return "~/" + s.substring(h.length() + 1);
                    }
                }
            }
        }
        return s;
    }

    /** 路径中间省略，尽量保留末尾文件名完整。 */
    public static String middleTruncatePath(String s, int maxLen) {
        if (s == null || s.isEmpty()) return "";
        if (maxLen <= 8 || s.length() <= maxLen) return s;
        int slash = s.lastIndexOf('/');
        String tail;
        if (slash > 0 && s.length() - slash <= maxLen - 4) {
            tail = s.substring(slash);
        } else {
            int keepTail = Math.max(8, maxLen / 2);
            tail = s.substring(Math.max(0, s.length() - keepTail));
        }
        int headLen = Math.max(3, maxLen - tail.length() - 1);
        if (headLen >= s.length()) return s;
        return s.substring(0, headLen) + "…" + tail;
    }

    public static boolean isPathLikeArg(ToolEntry entry) {
        if (entry == null || entry.isThinking()) return false;
        String cat = entry.category();
        return "read".equals(cat) || "edit".equals(cat);
    }

    public static boolean isImageToolEntry(ToolEntry entry) {
        if (entry == null || !"read".equals(entry.category())) return false;
        return hasImageExtension(entry.targetPath())
            || hasImageExtension(entry.inputPreview())
            || hasImageExtension(entry.summary());
    }

    /** 文件类工具（read/edit/write）解析可点击跳转路径，优先取参数 JSON 完整原路径，不存在失败行不显示 ↗。 */
    public static String resolveJumpPath(ToolEntry entry, String cwd) {
        if (entry == null || entry.isThinking()) return "";
        String cat = entry.category();
        if (!"read".equals(cat) && !"edit".equals(cat)) return "";
        if ("read".equals(cat) && entry.isNotFoundError()) return "";
        ToolEntry.InputLoc loc = entry.inputLocation();
        if (!loc.path().isEmpty()) {
            int sl = loc.startLine();
            return resolveCandidatePath(loc.path(), sl > 0 ? (":" + sl) : "", cwd, true);
        }
        String candidate = entry.targetPath();
        if (candidate.isEmpty()) return "";
        String lineSuf = "";
        int colon = candidate.lastIndexOf(':');
        if (colon > 0 && ToolStepBatchHelper.isLineRangeSuffix(candidate, colon + 1)) {
            lineSuf = ToolOutputPathSpanHelper.extractStartLineSuffix(candidate, colon);
            candidate = candidate.substring(0, colon);
        }
        if (candidate.isEmpty() || candidate.contains(" → ") || candidate.endsWith("…")) return "";
        return resolveCandidatePath(candidate, lineSuf, cwd, false);
    }

    private static String resolveCandidatePath(String candidate, String lineSuf, String cwd, boolean allowSpace) {
        if (candidate.startsWith("/")) return candidate + lineSuf;
        if (candidate.startsWith("~/")) {
            String cleanCwd = trimTrailingSlashes(cwd);
            if (cleanCwd.endsWith("/workspace")) {
                return cleanCwd.substring(0, cleanCwd.length() - "/workspace".length()) + "/" + candidate.substring(2) + lineSuf;
            }
            return "";
        }
        if ((!candidate.contains("/") && !candidate.contains(".")) || (!allowSpace && candidate.contains(" "))) return "";
        String cleanCwd = trimTrailingSlashes(cwd);
        return cleanCwd.isEmpty() ? "" : (cleanCwd + "/" + candidate + lineSuf);
    }

    /** 仅当步骤头显示文本完全由 name/summary/cwd/theme 决定（不依赖 inputPreview）时允许命中摘要缓存。 */
    public static boolean canCacheStepHead(ToolEntry entry) {
        if (entry == null || entry.summary().isEmpty()) return false;
        return entry.isThinking() || !ToolStepPreview.needsInputForSummary(entry.name(), entry.summary());
    }

    /** 构造完备的步骤头缓存键；若依赖 inputPreview（如步骤工具原始 JSON 摘要或空摘要）则返回 null 明确禁缓存。 */
    public static String stepHeadCacheKey(
        ToolEntry entry, String cwd, String skin, int toolColor, int fg3Decor, boolean dark
    ) {
        if (!canCacheStepHead(entry)) return null;
        return entry.isThinking() + "|" + entry.name() + "|" + entry.summary() + "|" + cwd
            + "|" + (skin == null ? "" : skin) + "|" + toolColor + "|" + fg3Decor + "|" + dark + "|" + NativeTheme.lang();
    }

    /** 纯 JVM 解析步骤头最终展示的参数文案（统一走 ToolStepPreview.resolveSummaryArg + 路径缩短/中间省略）。 */
    public static String resolveStepHeadArg(ToolEntry entry, String cwd) {
        if (entry == null) return "";
        if (entry.isThinking()) return entry.summary();
        String rawArg = ToolStepPreview.resolveSummaryArg(entry.name(), entry.summary(), entry.inputPreview());
        String arg = shortToolArg(rawArg, cwd);
        if (isPathLikeArg(entry) && arg.length() > 72) arg = middleTruncatePath(arg, 72);
        return arg;
    }

    public static CharSequence formatStepHead(ToolEntry entry, NativeTheme theme, String cwd) {
        String ck = stepHeadCacheKey(entry, cwd, theme.skin, theme.tokens.toolColor, theme.tokens.fg3Decor, theme.dark);
        if (ck != null) {
            synchronized (HEAD_CACHE) { CharSequence hit = HEAD_CACHE.get(ck); if (hit != null) return hit; }
        }
        SpannableStringBuilder sb = new SpannableStringBuilder();
        if (entry.isThinking()) {
            String title = NativeTheme.t("思考过程");
            sb.append(title);
            sb.setSpan(new ForegroundColorSpan(theme.tokens.rules.standaloneThinkTitleInk(theme.tokens, theme.dark)), 0, title.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            if (!entry.summary().isEmpty()) {
                int s = sb.length();
                sb.append(" ").append(entry.summary());
                sb.setSpan(new ForegroundColorSpan(ThemeTokens.withAlpha(theme.tokens.fg3Decor, 179)), s, sb.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                sb.setSpan(new RelativeSizeSpan(11f / 12f), s, sb.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            }
            CharSequence res = new SpannedString(sb);
            if (ck != null) synchronized (HEAD_CACHE) { HEAD_CACHE.put(ck, res); }
            return res;
        }
        String verb = toolVerb(entry.name());
        sb.append(verb);
        sb.setSpan(new ForegroundColorSpan(theme.tokens.toolColor), 0, verb.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        sb.setSpan(RichTextFormatter.typefaceSpan(theme.uiBoldTypeface), 0, verb.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        String arg = resolveStepHeadArg(entry, cwd);
        boolean pathLike = isPathLikeArg(entry);
        if (!arg.isEmpty()) {
            int s = sb.length();
            sb.append("  ").append(arg);
            sb.setSpan(new ForegroundColorSpan(theme.tokens.fg3Decor), s, sb.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            if (pathLike) {
                if (theme.monoTypeface != null) sb.setSpan(RichTextFormatter.typefaceSpan(theme.monoTypeface), s + 2, sb.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                sb.setSpan(new RelativeSizeSpan(11.5f / 12.5f), s + 2, sb.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            }
        }
        CharSequence res = new SpannedString(sb);
        if (ck != null) synchronized (HEAD_CACHE) { HEAD_CACHE.put(ck, res); }
        return res;
    }

    private static String trimTrailingSlashes(String p) {
        if (p == null) return "";
        String s = p.trim();
        while (s.length() > 1 && s.endsWith("/")) s = s.substring(0, s.length() - 1);
        return s;
    }

    private static void addPathWithAlias(List<String> out, String clean) {
        if (clean.isEmpty()) return;
        out.add(clean);
        if (clean.startsWith("/data/user/0/")) {
            out.add("/data/data/" + clean.substring("/data/user/0/".length()));
        } else if (clean.startsWith("/data/data/")) {
            out.add("/data/user/0/" + clean.substring("/data/data/".length()));
        }
    }

    private static boolean hasImageExtension(String inputPreview) {
        if (inputPreview == null || inputPreview.isEmpty()) return false;
        String s = inputPreview.toLowerCase(Locale.ROOT);
        return s.contains(".png") || s.contains(".jpg") || s.contains(".jpeg")
            || s.contains(".gif") || s.contains(".webp") || s.contains(".bmp")
            || s.contains(".ico") || s.contains(".svg")
            || s.contains(".avif") || s.contains(".heic") || s.contains(".heif");
    }

    public static String toolVerb(String name) {
        if (name == null || name.isEmpty()) return NativeTheme.t("执行");
        String n = ToolStepPreview.baseToolKey(name);
        String exact = switch (n) {
            case "read_file", "view_file", "read", "notebookread" -> NativeTheme.t("读取");
            case "write_file", "write_to_file", "write" -> NativeTheme.t("写入");
            case "edit_file", "replace_file_content", "multi_replace_file_content",
                 "edit", "multiedit", "notebookedit" -> NativeTheme.t("修改");
            case "run_command", "bash", "run_shell", "powershell" -> NativeTheme.t("运行");
            case "grep_search", "grep" -> NativeTheme.t("搜索");
            case "find_by_name", "glob" -> NativeTheme.t("查找");
            case "list_dir", "ls" -> NativeTheme.t("列目录");
            case "search_web", "websearch" -> NativeTheme.t("搜网页");
            case "read_url_content", "webfetch" -> NativeTheme.t("读网页");
            case "invoke_subagent", "agent", "task" -> NativeTheme.t("委派");
            case "run_workflow" -> NativeTheme.t("工作流");
            case "send_message" -> NativeTheme.t("发消息");
            case "ask_question", "askuserquestion" -> NativeTheme.t("询问");
            case "update_steps" -> NativeTheme.t("更新步骤");
            case "todowrite", "todoread" -> NativeTheme.t("更新待办");
            case "manage_task" -> NativeTheme.t("管理任务");
            case "schedule" -> NativeTheme.t("定时");
            default -> null;
        };
        if (exact != null) return exact;
        if (n.contains("fetch") || n.equals("read_url_content")) return NativeTheme.t("读网页");
        if (n.contains("web") || n.contains("url")) return NativeTheme.t("搜网页");
        if (n.contains("read") || n.contains("view")) return NativeTheme.t("读取");
        if (n.contains("write")) return NativeTheme.t("写入");
        if (n.contains("edit") || n.contains("replace")) return NativeTheme.t("修改");
        if (n.contains("bash") || n.contains("command") || n.contains("shell")) return NativeTheme.t("运行");
        if (n.contains("grep") || n.contains("find") || n.contains("list")) return NativeTheme.t("查找");
        if (n.contains("workflow")) return NativeTheme.t("工作流");
        if (n.contains("agent")) return NativeTheme.t("委派");
        if (n.contains("message")) return NativeTheme.t("发消息");
        if (n.contains("todo")) return NativeTheme.t("更新待办");
        if (n.contains("step")) return NativeTheme.t("更新步骤");
        if (n.contains("schedule")) return NativeTheme.t("定时");
        if (n.contains("ask")) return NativeTheme.t("询问");
        return name;
    }

    public static String toolIconName(String name, String inputPreview) {
        if (name == null || name.isEmpty()) return "ic_tool_shell";
        String n = ToolStepPreview.baseToolKey(name);
        if (n.contains("web") || n.contains("url") || n.contains("fetch")) return "ic_tool_web";
        if (n.contains("image") || n.contains("img")) return "ic_tool_img";
        if (n.contains("read") || n.contains("view")) {
            return hasImageExtension(inputPreview) ? "ic_tool_img" : "ic_tool_read";
        }
        if (n.contains("edit") || n.contains("write") || n.contains("replace")) return "ic_tool_edit";
        if (n.equals("ls") || n.contains("grep") || n.contains("find") || n.contains("glob") || n.contains("list_dir")) {
            return "ic_tool_search";
        }
        if (n.contains("todo") || n.contains("step") || n.equals("manage_task")
            || n.equals("taskcreate") || n.equals("taskupdate") || n.equals("tasklist") || n.equals("taskget")) {
            return "ic_tool_list";
        }
        if (n.contains("agent") || n.contains("workflow") || n.equals("task")) return "ic_tool_agent";
        if (n.contains("message") || n.contains("msg")) return "ic_tool_msg";
        if (n.contains("schedule") || n.contains("cron") || n.contains("timer")) return "ic_tool_clock";
        if (n.contains("ask")) return "ic_tool_ask";
        return "ic_tool_shell";
    }
}
