package ha.chi.neo.ui.widgets;

import android.content.Context;
import android.text.SpannableStringBuilder;
import android.text.Spanned;
import android.text.TextUtils;
import android.text.style.ForegroundColorSpan;
import android.text.style.RelativeSizeSpan;
import android.util.TypedValue;
import android.view.View;
import android.widget.LinearLayout;

import ha.chi.neo.ui.model.ToolEntry;
import ha.chi.neo.ui.theme.NativeTheme;
import ha.chi.neo.ui.theme.SkinRules;
import ha.chi.neo.ui.theme.ThemeIcons;
import ha.chi.neo.ui.theme.ToggleTriangleDrawable;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;

/**
 * 连续同类已完成工具步骤批量折叠辅助类（对齐 Web foldRuns：读取 N 张图片 / 运行 N 条命令等）。
 */
public final class ToolStepBatchHelper {
    public record FoldedStep(
        boolean isBatch,
        String category,
        boolean allImages,
        String key,
        List<ToolEntry> entries,
        int startIndex
    ) {}

    private ToolStepBatchHelper() {}

    public static List<FoldedStep> foldRuns(List<ToolEntry> items, String groupBlockId) {
        return foldRuns(items, groupBlockId, 0);
    }

    /** The input may be a page slice. Keys and row positions still refer to the original group. */
    public static List<FoldedStep> foldRuns(List<ToolEntry> items, String groupBlockId, int startIndex) {
        if (items == null || items.isEmpty()) return List.of();
        String gid = groupBlockId == null ? "" : groupBlockId;
        if (countTools(items) < 3) {
            List<FoldedStep> flat = new ArrayList<>(items.size());
            for (int i = 0; i < items.size(); i++) {
                ToolEntry e = items.get(i);
                int index = startIndex + i;
                String key = childStepKey(gid, index, e);
                flat.add(new FoldedStep(false, "", false, key, List.of(e), index));
            }
            return flat;
        }
        List<FoldedStep> out = new ArrayList<>(items.size());
        List<ToolEntry> run = new ArrayList<>();
        String runCat = "";
        int runStart = 0;

        for (int i = 0; i < items.size(); i++) {
            ToolEntry e = items.get(i);
            int index = startIndex + i;
            String cat = foldableCategory(e);
            if (cat.isEmpty()) {
                flushRun(out, run, runCat, runStart, gid);
                out.add(new FoldedStep(false, "", false,
                    childStepKey(gid, index, e), List.of(e), index));
                continue;
            }
            if (!run.isEmpty() && !runCat.equals(cat)) {
                flushRun(out, run, runCat, runStart, gid);
            }
            if (run.isEmpty()) {
                runCat = cat;
                runStart = index;
            }
            run.add(e);
        }
        flushRun(out, run, runCat, runStart, gid);
        return out;
    }

    public static String childStepKey(String groupBlockId, int absoluteIndex, ToolEntry step) {
        return !step.id().isEmpty() ? step.id() : (groupBlockId == null ? "" : groupBlockId) + ":" + absoluteIndex;
    }

    private static int countTools(List<ToolEntry> items) {
        int n = 0;
        for (ToolEntry e : items) {
            if (e != null && !e.isThinking()) n++;
        }
        return n;
    }

    private static String foldableCategory(ToolEntry e) {
        if (e == null || e.isThinking() || !e.isDone()) return "";
        String cat = e.category();
        return switch (cat) {
            case "read", "edit", "shell", "search" -> cat;
            default -> "";
        };
    }

    private static void flushRun(
        List<FoldedStep> out,
        List<ToolEntry> run,
        String runCat,
        int runStart,
        String gid
    ) {
        if (run.isEmpty()) return;
        if (run.size() >= 2) {
            boolean allImgs = "read".equals(runCat);
            if (allImgs) {
                for (ToolEntry e : run) {
                    if (!ToolStepContentFormatter.isImageToolEntry(e)) {
                        allImgs = false;
                        break;
                    }
                }
            }
            String firstId = run.get(0).id();
            String key = gid + ":run:" + runCat + ":" + (!firstId.isEmpty() ? firstId : String.valueOf(runStart));
            out.add(new FoldedStep(true, runCat, allImgs, key, List.copyOf(run), runStart));
        } else {
            ToolEntry single = run.get(0);
            String key = childStepKey(gid, runStart, single);
            out.add(new FoldedStep(false, "", false, key, List.of(single), runStart));
        }
        run.clear();
    }

    public static String batchSummaryLabel(FoldedStep batch) {
        int n = batch.entries().size();
        return switch (batch.category()) {
            case "read" -> batch.allImages()
                ? NativeTheme.f("读取 {0} 张图片", n)
                : NativeTheme.f("读取 {0} 个文件", n);
            case "edit" -> NativeTheme.f("修改 {0} 个文件", n);
            case "shell" -> NativeTheme.f("运行 {0} 条命令", n);
            case "search" -> NativeTheme.f("搜索 {0} 次", n);
            default -> NativeTheme.f("{0} 个步骤", n);
        };
    }

    public static String batchIconName(FoldedStep batch) {
        if ("read".equals(batch.category()) && batch.allImages()) return "ic_tool_img";
        return switch (batch.category()) {
            case "read" -> "ic_tool_read";
            case "edit" -> "ic_tool_edit";
            case "search" -> "ic_tool_search";
            default -> "ic_tool_shell";
        };
    }

    public static String extractBatchPeek(FoldedStep batch, String cwd) {
        if (batch == null || batch.entries().isEmpty()) return "";
        ToolEntry first = batch.entries().get(0);
        if ("read".equals(batch.category()) || "edit".equals(batch.category())) {
            String path = extractPathFromInput(first.inputPreview());
            if (path.isEmpty()) path = first.targetPath();
            path = stripLineRangeSuffix(path);
            int sl = path.lastIndexOf('/');
            if (sl >= 0 && sl + 1 < path.length()) path = path.substring(sl + 1);
            return path.trim();
        }
        String peek = first.targetPath();
        return peek.isEmpty() ? "" : ToolStepContentFormatter.shortToolArg(peek, cwd);
    }

    private static String extractPathFromInput(String inputPreview) {
        if (inputPreview == null || inputPreview.isEmpty()) return "";
        String[] keys = { "Path", "file_path", "path", "TargetFile", "AbsolutePath" };
        // 先走零异常、零整对象分配的轻量字段扫描，覆盖完整与截断 JSON 预览
        for (String key : keys) {
            String v = extractJsonStringField(inputPreview, key);
            if (!v.isEmpty()) return v;
        }
        return "";
    }

    private static String extractJsonStringField(String raw, String key) {
        String needle = "\"" + key + "\"";
        int idx = raw.indexOf(needle);
        if (idx < 0) return "";
        int i = idx + needle.length();
        int len = raw.length();
        while (i < len && Character.isWhitespace(raw.charAt(i))) i++;
        if (i >= len || raw.charAt(i) != ':') return "";
        i++;
        while (i < len && Character.isWhitespace(raw.charAt(i))) i++;
        if (i >= len || raw.charAt(i) != '"') return "";
        i++;
        StringBuilder sb = new StringBuilder();
        while (i < len) {
            char c = raw.charAt(i++);
            if (c == '\\' && i < len) {
                char esc = raw.charAt(i++);
                if (esc == '"' || esc == '\\' || esc == '/') sb.append(esc);
                else if (esc == 'n') sb.append('\n');
                else if (esc == 't') sb.append('\t');
            } else if (c == '"') {
                break;
            } else {
                sb.append(c);
            }
        }
        return sb.toString().trim();
    }

    /** 零正则校验 :10 或 :10-20 行号后缀（避免 UI 线程频繁编译 Pattern）。 */
    public static boolean isLineRangeSuffix(String s, int from) {
        if (s == null || from < 0 || from >= s.length()) return false;
        int i = from, len = s.length();
        if (s.charAt(i) < '0' || s.charAt(i) > '9') return false;
        while (i < len && s.charAt(i) >= '0' && s.charAt(i) <= '9') i++;
        if (i == len) return true;
        if (s.charAt(i) != '-') return false;
        i++;
        while (i < len && s.charAt(i) >= '0' && s.charAt(i) <= '9') i++;
        return i == len;
    }

    private static String stripLineRangeSuffix(String path) {
        if (path == null || path.isEmpty()) return "";
        int colon = path.lastIndexOf(':');
        if (colon > 0 && isLineRangeSuffix(path, colon + 1)) {
            return path.substring(0, colon);
        }
        return path;
    }

    public static CharSequence formatBatchHead(FoldedStep batch, NativeTheme theme, String cwd) {
        String label = batchSummaryLabel(batch);
        SpannableStringBuilder sb = new SpannableStringBuilder();
        int sp = label.indexOf(' ');
        if (sp > 0) {
            sb.append(label, 0, sp);
            sb.setSpan(new ForegroundColorSpan(theme.tokens.toolColor), 0, sp, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            sb.setSpan(RichTextFormatter.typefaceSpan(theme.uiBoldTypeface), 0, sp, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            int restStart = sb.length();
            sb.append("  ").append(label.substring(sp + 1));
            sb.setSpan(new ForegroundColorSpan(theme.fgSub), restStart, sb.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        } else {
            sb.append(label);
            sb.setSpan(new ForegroundColorSpan(theme.tokens.toolColor), 0, label.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            sb.setSpan(RichTextFormatter.typefaceSpan(theme.uiBoldTypeface), 0, label.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        }
        String peek = extractBatchPeek(batch, cwd);
        if (!peek.isEmpty()) {
            int s = sb.length();
            sb.append("  ").append(NativeTheme.f("{0} 等", peek));
            sb.setSpan(new ForegroundColorSpan(theme.tokens.fg3Decor), s, sb.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            sb.setSpan(new RelativeSizeSpan(11.5f / 12.5f), s, sb.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        }
        return sb;
    }

    public static void bindBatchRow(
        Context ctx,
        ToolStepViewHelper.RowViews rv,
        FoldedStep batch,
        String groupBlockId,
        NativeTheme theme,
        String cwd,
        boolean expanded,
        ToolStepViewHelper.StepExpandState expandState,
        Consumer<ToolEntry> onStepLongClick,
        Consumer<String> onLinkClick
    ) {
        boolean batchModeChanged = rv.theme != theme || rv.headRow.getBackground() != rv.bg;
        if (batchModeChanged) {
            SkinRules rules = theme.tokens.rules;
            rv.box.setMinimumHeight(0);
            rv.headRow.setMinimumHeight(theme.dp(35));
            rv.bg.setColor(theme.tokens.bg2);
            rv.bg.setCornerRadius(theme.dpF(rules.toolCardCornerDp()));
            rv.bg.setStroke(theme.borderPx(1f), rules.toolCardBorderColor(theme.tokens, theme.dark));
            if (rv.box.getBackground() != null) rv.box.setBackground(null);
            rv.headRow.setBackground(rv.bg);
            rv.headRow.setPadding(theme.dp(10), theme.dp(7), theme.dp(10), theme.dp(7));
            rv.chevBg.configure(theme.tokens.fg3Decor, theme.dpF(ToggleTriangleDrawable.sideDp(false)));
            ToolStepViewHelper.setMarginEndIfChanged(rv.chev, theme.dp(8));
            rv.head.setTypeface(theme.uiTypeface);
            rv.head.setTextSize(TypedValue.COMPLEX_UNIT_SP, theme.uiSp(12.5f));
            rv.head.setIncludeFontPadding(false);
            rv.head.setEllipsize(TextUtils.TruncateAt.END);
        }
        rv.lastIsThinkInit = false;
        rv.chevBg.setExpanded(expanded);

        if (rv.icon.getVisibility() != View.VISIBLE) rv.icon.setVisibility(View.VISIBLE);
        String iconName = batchIconName(batch);
        if (rv.theme != theme || !iconName.equals(rv.lastIconName)) {
            rv.lastIconName = iconName;
            ThemeIcons.applyTo(rv.icon, iconName, theme.tokens.fg3Decor);
        }

        CharSequence headText = formatBatchHead(batch, theme, cwd);
        String headStr = headText.toString();
        if (batchModeChanged || !headStr.equals(rv.lastHead)) {
            rv.lastHead = headStr;
            rv.head.setText(headText);
        }

        // 折叠批量摘要行右侧不显示「完成」标签
        if (rv.status != null && (rv.status.getVisibility() != View.GONE || rv.status.getTag() != null)) {
            ToolGroupHeadHelper.applySpinningIcon(rv.status, false, theme.fgMuted, theme);
            rv.status.setVisibility(View.GONE);
        }
        rv.lastStatus = "";
        rv.lastError = false;
        if (rv.jumpBtn != null && rv.jumpBtn.getVisibility() != View.GONE) rv.jumpBtn.setVisibility(View.GONE);
        if (rv.bodyTopDivider != null && rv.bodyTopDivider.getVisibility() != View.GONE) rv.bodyTopDivider.setVisibility(View.GONE);
        if (rv.bodyBox != null && rv.bodyBox.getVisibility() != View.GONE) rv.bodyBox.setVisibility(View.GONE);
        rv.bodyBindState.onBind(false, batch.key());
        if (rv.richVisible || !rv.lastRichKey.isEmpty()) ToolStepRichBodyHelper.clearRichSection(rv);
        rv.outVisible = false;
        rv.inpVisible = false;
        rv.stepExpanded = expanded;
        rv.theme = theme;

        bindBatchChildren(ctx, rv, batch, groupBlockId, theme, cwd, expanded, expandState, onStepLongClick, onLinkClick);

        rv.headRow.setOnClickListener(v -> {
            boolean next = !rv.stepExpanded;
            rv.stepExpanded = next;
            if (expandState != null) expandState.setExpanded(batch.key(), next);
            rv.chevBg.setExpanded(next);
            bindBatchChildren(ctx, rv, batch, groupBlockId, theme, cwd, next, expandState, onStepLongClick, onLinkClick);
        });
        rv.headRow.setOnLongClickListener(null);
        rv.headRow.setLongClickable(false);
        rv.box.setOnLongClickListener(null);
        rv.box.setLongClickable(false);
    }

    @SuppressWarnings("unchecked")
    static void stopBatchSpinners(ToolStepViewHelper.RowViews rv) {
        if (rv == null || rv.subBox == null || !(rv.subBox.getTag() instanceof List<?> l)) return;
        List<ToolStepViewHelper.RowViews> childPool = (List<ToolStepViewHelper.RowViews>) l;
        for (int i = 0; i < childPool.size(); i++) {
            if (childPool.get(i).status != null) ToolGroupHeadHelper.applySpinningIcon(childPool.get(i).status, false, 0, null);
        }
    }

    @SuppressWarnings("unchecked")
    private static void bindBatchChildren(
        Context ctx,
        ToolStepViewHelper.RowViews rv,
        FoldedStep batch,
        String groupBlockId,
        NativeTheme theme,
        String cwd,
        boolean expanded,
        ToolStepViewHelper.StepExpandState expandState,
        Consumer<ToolEntry> onStepLongClick,
        Consumer<String> onLinkClick
    ) {
        if (!expanded) {
            stopBatchSpinners(rv);
            if (rv.subBox != null) {
                if (rv.subBox.getVisibility() != View.GONE) rv.subBox.setVisibility(View.GONE);
                trimBatchChildPool(rv.subBox, 4);
            }
            return;
        }
        LinearLayout subBox = rv.ensureSubBox();
        subBox.setPadding(0, 0, 0, 0);
        if (subBox.getVisibility() != View.VISIBLE) subBox.setVisibility(View.VISIBLE);
        List<ToolEntry> items = batch.entries();
        List<ToolStepViewHelper.RowViews> childPool = subBox.getTag() instanceof List<?> l
            ? (List<ToolStepViewHelper.RowViews>) l
            : new ArrayList<>();
        subBox.setTag(childPool);

        for (int i = 0; i < items.size(); i++) {
            ToolStepViewHelper.RowViews crv;
            if (i < childPool.size()) {
                crv = childPool.get(i);
            } else {
                crv = new ToolStepViewHelper.RowViews(ctx, theme);
                LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
                lp.topMargin = theme.dp(6);
                subBox.addView(crv.box, lp);
                childPool.add(crv);
            }
            if (crv.box.getVisibility() != View.VISIBLE) crv.box.setVisibility(View.VISIBLE);
            ToolEntry step = items.get(i);
            String stepKey = childStepKey(groupBlockId, batch.startIndex() + i, step);
            boolean stepOpen = expandState != null && expandState.isExpanded(stepKey);
            ToolStepViewHelper.bindSingleRowInteractive(
                crv, step, stepKey, theme, stepOpen, cwd, expandState, onStepLongClick, onLinkClick
            );
        }
        for (int i = items.size(); i < childPool.size(); i++) {
            ToolStepViewHelper.RowViews extra = childPool.get(i);
            if (extra.status != null) ToolGroupHeadHelper.applySpinningIcon(extra.status, false, theme.fgMuted, theme);
            if (extra.richVisible || !extra.lastRichKey.isEmpty()) ToolStepRichBodyHelper.clearRichSection(extra);
            extra.bodyBindState.reset();
            extra.stepExpanded = false;
            extra.headRow.setOnClickListener(null);
            if (extra.jumpBtn != null) extra.jumpBtn.setOnClickListener(null);
            if (extra.box.getVisibility() != View.GONE) extra.box.setVisibility(View.GONE);
        }
    }

    @SuppressWarnings("unchecked")
    static void trimBatchChildPool(LinearLayout subBox, int keepMax) {
        if (subBox == null || !(subBox.getTag() instanceof List<?> l)) return;
        List<ToolStepViewHelper.RowViews> childPool = (List<ToolStepViewHelper.RowViews>) l;
        int cur = childPool.size();
        if (cur <= keepMax) return;
        for (int i = cur - 1; i >= keepMax; i--) {
            ToolStepViewHelper.RowViews removed = childPool.remove(i);
            if (removed.status != null) ToolGroupHeadHelper.applySpinningIcon(removed.status, false, 0, null);
            if (removed.richVisible || !removed.lastRichKey.isEmpty()) ToolStepRichBodyHelper.clearRichSection(removed);
            removed.bodyBindState.reset();
            removed.stepExpanded = false;
            removed.headRow.setOnClickListener(null);
            if (removed.jumpBtn != null) removed.jumpBtn.setOnClickListener(null);
        }
        int childCount = subBox.getChildCount();
        if (childCount > keepMax) subBox.removeViews(keepMax, childCount - keepMax);
    }
}
