package ha.chi.neo.ui.widgets;

import android.content.Context;
import android.graphics.drawable.GradientDrawable;
import android.text.SpannableStringBuilder;
import android.text.Spanned;
import android.text.TextUtils;
import android.text.style.ForegroundColorSpan;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import ha.chi.neo.ui.model.DrawerModels;
import ha.chi.neo.ui.theme.NativeTheme;
import ha.chi.neo.ui.theme.ThemeIcons;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Consumer;

/** AgentsMiniStripView 子代理 2 行富卡片（.agr）与底部联络轨迹（.agc-feed）构建辅助类。 */
public final class AgentCardHelper {
    public static final int AG_RECENT = 3;

    public record RunningMetaRef(DrawerModels.AgentRecord agent, TextView metaView) {}

    private AgentCardHelper() {}

    public static String fmtDur(long ms) {
        if (ms <= 0L) return "0s";
        long totalSec = ms / 1000L;
        if (totalSec < 60L) return totalSec + "s";
        long m = totalSec / 60L;
        if (m < 60L) return String.format(Locale.ROOT, "%dm %02ds", m, totalSec % 60L);
        return String.format(Locale.ROOT, "%dh %02dm", m / 60L, m % 60L);
    }

    public static String formatAgentMeta(DrawerModels.AgentRecord a, long nowMs) {
        String stepStr = a.steps() > 0 ? NativeTheme.f("{0} 步", a.steps()) : "";
        long runBase = a.runAt() > 0L ? a.runAt() : a.at();
        String dur = "";
        if (a.endAt() > 0L && runBase > 0L && a.endAt() >= runBase) dur = fmtDur(a.endAt() - runBase);
        else if ("running".equals(a.status()) && runBase > 0L && nowMs >= runBase) dur = fmtDur(nowMs - runBase);
        if (!stepStr.isEmpty() && !dur.isEmpty()) return stepStr + " · " + dur;
        return !stepStr.isEmpty() ? stepStr : dur;
    }

    public static String resolveAgentName(String id, List<DrawerModels.AgentRecord> agents) {
        if ("main".equals(id)) return NativeTheme.t("主会话");
        if (id == null || id.isEmpty()) return "?";
        if (agents != null) {
            for (DrawerModels.AgentRecord a : agents) if (id.equals(a.id())) return a.name();
        }
        return id.length() > 8 ? id.substring(0, 8) : id;
    }

    public static List<DrawerModels.AgentTraceItem> collectTraces(List<DrawerModels.AgentRecord> agents) {
        if (agents == null || agents.isEmpty()) return List.of();
        Map<String, DrawerModels.AgentTraceItem> dedup = new LinkedHashMap<>();
        for (DrawerModels.AgentRecord a : agents) {
            for (DrawerModels.AgentTraceItem item : a.trace()) {
                String k = !item.mid().isEmpty()
                    ? item.mid() : (item.from() + "|" + item.to() + "|" + item.at() + "|" + item.why());
                dedup.putIfAbsent(k, item);
            }
        }
        List<DrawerModels.AgentTraceItem> list = new ArrayList<>(dedup.values());
        list.sort(Comparator.comparingLong(DrawerModels.AgentTraceItem::at));
        return list;
    }

    static View buildAgentRow(
        Context ctx, DrawerModels.AgentRecord a, NativeTheme theme, long nowMs,
        List<RunningMetaRef> runningRefs, AgentsMiniStripView.OnAgentClick onAgentClick, Consumer<String> onLinkClick
    ) {
        LinearLayout card = new LinearLayout(ctx);
        card.setOrientation(LinearLayout.VERTICAL);
        int indent = theme.dp(10 + Math.min(3, Math.max(0, a.depth() - 1)) * 12);
        card.setPadding(indent, theme.dp(7), theme.dp(10), theme.dp(7));

        LinearLayout row1 = new LinearLayout(ctx);
        row1.setOrientation(LinearLayout.HORIZONTAL);
        row1.setGravity(Gravity.CENTER_VERTICAL);
        card.addView(row1, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        View dot = new View(ctx);
        GradientDrawable dd = new GradientDrawable();
        dd.setShape(GradientDrawable.OVAL);
        dd.setColor("running".equals(a.status()) ? theme.tokens.dotWarn
            : "done".equals(a.status()) ? theme.okColor : theme.errColor);
        dot.setBackground(dd);
        LinearLayout.LayoutParams dlp = new LinearLayout.LayoutParams(theme.dp(6), theme.dp(6));
        dlp.setMarginEnd(theme.dp(7));
        row1.addView(dot, dlp);

        TextView nameTv = makeText(ctx, a.name(), 12.5f, theme.fg, true, 1, theme);
        row1.addView(nameTv, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        TextView metaTv = makeText(ctx, formatAgentMeta(a, nowMs), 11.5f, theme.tokens.fg3Decor, false, 1, theme);
        LinearLayout.LayoutParams mlp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        mlp.setMarginStart(theme.dp(8));
        row1.addView(metaTv, mlp);
        if ("running".equals(a.status()) && runningRefs != null) runningRefs.add(new RunningMetaRef(a, metaTv));

        String line2 = "running".equals(a.status()) ? a.now() : a.why();
        boolean hasBrief = !a.brief().isEmpty(), hasReport = !a.report().isEmpty();
        if (!line2.isEmpty() || hasBrief || hasReport) {
            LinearLayout row2 = new LinearLayout(ctx);
            row2.setOrientation(LinearLayout.HORIZONTAL);
            row2.setGravity(Gravity.CENTER_VERTICAL);
            row2.setPadding(theme.dp(13), theme.dp(2), 0, 0);
            card.addView(row2, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
            TextView sumTv = makeText(ctx, line2, 12f, theme.fgSub, false, 1, theme);
            row2.addView(sumTv, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            if (hasBrief) row2.addView(makeBlueLink(ctx, NativeTheme.t("交代"), theme, () -> {
                if (onLinkClick != null) onLinkClick.accept(a.brief());
            }));
            if (hasReport) row2.addView(makeBlueLink(ctx, NativeTheme.t("汇报"), theme, () -> {
                if (onLinkClick != null) onLinkClick.accept(a.report());
            }));
        }
        card.setOnClickListener(v -> {
            if (onAgentClick != null) onAgentClick.onOpenAgent(a.tool(), a.name());
        });
        return card;
    }

    static void bindTraceFeed(
        Context ctx, LinearLayout feedBox, List<DrawerModels.AgentRecord> agents, NativeTheme theme,
        boolean showAllMsgs, Runnable onToggleShowAll, Consumer<String> onLinkClick
    ) {
        feedBox.removeAllViews();
        List<DrawerModels.AgentTraceItem> traces = collectTraces(agents);
        String summaryFile = "";
        boolean anyRunning = false;
        for (DrawerModels.AgentRecord a : agents) {
            if ("running".equals(a.status())) anyRunning = true;
            if (summaryFile.isEmpty() && !a.summaryFile().isEmpty()) summaryFile = a.summaryFile();
        }
        boolean showSum = !anyRunning && !summaryFile.isEmpty();
        if (traces.isEmpty() && !showSum) { feedBox.setVisibility(View.GONE); return; }
        feedBox.setVisibility(View.VISIBLE);

        View sep = new View(ctx);
        sep.setBackgroundColor(theme.tokens.border);
        feedBox.addView(sep, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, theme.borderPx(1f)));

        if (traces.size() > AG_RECENT) {
            TextView more = makeText(ctx, showAllMsgs ? NativeTheme.t("收起")
                : NativeTheme.f("联络 {0} 条", traces.size()), 11.5f, theme.tokens.toolColor, false, 1, theme);
            more.setPadding(theme.dp(10), theme.dp(5), theme.dp(10), theme.dp(2));
            more.setOnClickListener(v -> { if (onToggleShowAll != null) onToggleShowAll.run(); });
            feedBox.addView(more);
        }

        List<DrawerModels.AgentTraceItem> visible = showAllMsgs || traces.size() <= AG_RECENT
            ? traces : traces.subList(traces.size() - AG_RECENT, traces.size());
        for (DrawerModels.AgentTraceItem item : visible) {
            feedBox.addView(buildTraceRow(ctx, item, agents, theme, onLinkClick));
        }

        if (showSum) {
            final String sumPath = summaryFile;
            TextView sumLink = makeBlueLink(ctx, NativeTheme.t("汇总"), theme, () -> {
                if (onLinkClick != null) onLinkClick.accept(sumPath);
            });
            sumLink.setPadding(theme.dp(10), theme.dp(2), theme.dp(10), theme.dp(6));
            feedBox.addView(sumLink);
        }
    }

    private static View buildTraceRow(
        Context ctx, DrawerModels.AgentTraceItem item, List<DrawerModels.AgentRecord> agents,
        NativeTheme theme, Consumer<String> onLinkClick
    ) {
        LinearLayout row = new LinearLayout(ctx);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(theme.dp(10), theme.dp(4), theme.dp(10), theme.dp(4));

        SpannableStringBuilder sb = new SpannableStringBuilder();
        String route = resolveAgentName(item.from(), agents) + " → " + resolveAgentName(item.to(), agents);
        sb.append(route);
        sb.setSpan(new ForegroundColorSpan(theme.fgSub), 0, route.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        if (!item.why().isEmpty()) {
            int s = sb.length();
            sb.append("  ").append(item.why());
            sb.setSpan(new ForegroundColorSpan(theme.tokens.fg3Decor), s, sb.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        }
        if (!item.ok()) {
            int s = sb.length();
            sb.append("  ").append(NativeTheme.t("未送达"));
            sb.setSpan(new ForegroundColorSpan(theme.errColor), s, sb.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        }

        TextView tv = makeText(ctx, "", 11.5f, theme.fgSub, false, 2, theme);
        tv.setText(sb);
        row.addView(tv, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        if (!item.file().isEmpty()) {
            ImageView clip = new ImageView(ctx);
            clip.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
            ThemeIcons.applyTo(clip, "ic_clip", theme.tokens.toolColor);
            clip.setPadding(theme.dp(4), theme.dp(2), 0, theme.dp(2));
            clip.setOnClickListener(v -> { if (onLinkClick != null) onLinkClick.accept(item.file()); });
            LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(theme.dp(18), theme.dp(18));
            clp.setMarginStart(theme.dp(6));
            row.addView(clip, clp);
        }
        return row;
    }

    private static TextView makeText(
        Context ctx, String text, float cssSp, int color, boolean bold, int maxLines, NativeTheme theme
    ) {
        TextView tv = new TextView(ctx);
        tv.setText(text);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, theme.uiSp(cssSp));
        tv.setTypeface(bold ? theme.uiBoldTypeface : theme.uiTypeface);
        tv.setIncludeFontPadding(false);
        tv.setTextColor(color);
        tv.setMaxLines(maxLines);
        tv.setEllipsize(TextUtils.TruncateAt.END);
        return tv;
    }

    private static TextView makeBlueLink(Context ctx, String text, NativeTheme theme, Runnable onClick) {
        TextView tv = makeText(ctx, text, 12f, theme.tokens.toolColor, false, 1, theme);
        tv.setPadding(theme.dp(8), theme.dp(2), theme.dp(2), theme.dp(2));
        tv.setOnClickListener(v -> onClick.run());
        return tv;
    }
}
