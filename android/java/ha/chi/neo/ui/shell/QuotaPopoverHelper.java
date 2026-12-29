package ha.chi.neo.ui.shell;

import android.content.Context;
import android.graphics.Rect;
import android.graphics.drawable.GradientDrawable;
import android.os.Handler;
import android.os.Looper;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.PopupWindow;
import android.widget.ScrollView;
import android.widget.TextView;

import ha.chi.neo.ui.model.ComposerModels;
import ha.chi.neo.ui.model.ContextUsageState;
import ha.chi.neo.ui.model.JsonWriter;
import ha.chi.neo.ui.model.MiniJson;
import ha.chi.neo.ui.theme.NativeTheme;
import ha.chi.neo.ui.theme.SkinRules;
import ha.chi.neo.ui.theme.SkinVisuals;
import ha.chi.neo.ui.theme.ThemeDialogHelper;
import ha.chi.neo.ui.theme.UiToast;
import ha.chi.neo.ui.theme.UiCopy;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 轻量无遮罩顶栏锚定额度与上下文速览浮卡（对齐 Web .qcard，≤ 450 行）。
 */
public final class QuotaPopoverHelper {
    public record QuotaWarnResult(String message, String updatedWarnedJson) {}
    private static final int MAX_BUCKETS = 4;
    private static ActiveState active;

    private static final class ActiveState {
        final PopupWindow pop;
        final LinearLayout card, bodyBox;
        final Handler ui = new Handler(Looper.getMainLooper());
        NativeTheme theme;
        ContextUsageState usage;
        ComposerModels.QuotaBrief quota;
        Runnable onRefreshQuota, onOpenUsage;
        TextView titleTv, refreshTv;
        FrameLayout overlayHost;
        boolean refreshing;
        final Runnable resetRefreshGuard = () -> setRefreshing(false);

        ActiveState(PopupWindow pop, LinearLayout card, LinearLayout bodyBox, NativeTheme theme) {
            this.pop = pop; this.card = card; this.bodyBox = bodyBox; this.theme = theme;
        }

        void setRefreshing(boolean busy) {
            refreshing = busy;
            ui.removeCallbacks(resetRefreshGuard);
            if (refreshTv != null) {
                refreshTv.setEnabled(!busy);
                refreshTv.setAlpha(busy ? 0.5f : 1f);
                refreshTv.setText(NativeTheme.t(busy ? "刷新中…" : "刷新"));
            }
            if (busy) ui.postDelayed(resetRefreshGuard, 26_000L);
        }
    }

    private QuotaPopoverHelper() {}

    static void show(View anchor, NativeTheme theme, ContextUsageState usage,
                     ComposerModels.QuotaBrief quota, Runnable onRefreshQuota, Runnable onOpenUsage) {
        if (anchor == null || theme == null) return;
        dismiss();
        Context ctx = anchor.getContext();
        if (ctx == null) return;
        int availW = anchor.getWidth() > 0 ? anchor.getWidth() : ctx.getResources().getDisplayMetrics().widthPixels;
        int popW = Math.max(theme.dp(220), Math.min(theme.dp(380), Math.min(availW, theme.dp(860)) - theme.dp(16)));
        SkinRules rules = theme.tokens.rules;
        LinearLayout card = new LinearLayout(ctx);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setPadding(theme.dp(14), theme.dp(12), theme.dp(14), theme.dp(12));
        ThemeDialogHelper.applyLightShadow(card, 0f, SkinVisuals.cardShadowColor(rules, theme.dark));
        GradientDrawable bg = roundRect(rules.panelBgColor(theme.tokens, theme.dark), theme.dpF(14f));
        bg.setStroke(theme.borderPx(1f), theme.tokens.border);
        card.setBackground(bg);
        LinearLayout bodyBox = new LinearLayout(ctx);
        bodyBox.setOrientation(LinearLayout.VERTICAL);
        PopupWindow pop = new PopupWindow(card, popW, WindowManager.LayoutParams.WRAP_CONTENT, true);
        ThemeDialogHelper.preparePopupWindow(pop, ctx, bg, 0f);
        pop.setInputMethodMode(PopupWindow.INPUT_METHOD_NOT_NEEDED);
        ActiveState st = new ActiveState(pop, card, bodyBox, theme);
        st.usage = usage == null ? ContextUsageState.EMPTY : usage;
        st.quota = quota == null ? ComposerModels.QuotaBrief.EMPTY : quota;
        st.onRefreshQuota = onRefreshQuota;
        st.onOpenUsage = onOpenUsage;
        active = st;
        buildChrome(ctx, st, anchor);
        renderBody(ctx, st);
        pop.setOnDismissListener(() -> {
            st.ui.removeCallbacks(st.resetRefreshGuard);
            if (st.overlayHost != null) { UiToast.unregisterOverlayHost(st.overlayHost); st.overlayHost = null; }
            if (active == st) active = null;
        });
        int xOff = Math.max(theme.dp(8), (availW - popW) / 2);
        try {
            pop.showAsDropDown(anchor, xOff, theme.dp(6), Gravity.START);
            View rootView = pop.getContentView() != null ? pop.getContentView().getRootView() : null;
            if (rootView instanceof FrameLayout fl) { st.overlayHost = fl; UiToast.registerOverlayHost(fl); }
        } catch (WindowManager.BadTokenException ignored) { /* Activity 已销毁或窗口未就绪时安全忽略 */ dismiss(); }
    }

    static void updateIfShowing(NativeTheme theme, ContextUsageState usage, ComposerModels.QuotaBrief quota) {
        ActiveState st = active;
        if (st == null || !st.pop.isShowing()) return;
        if (theme != null) st.theme = theme;
        st.usage = usage == null ? ContextUsageState.EMPTY : usage;
        st.quota = quota == null ? ComposerModels.QuotaBrief.EMPTY : quota;
        st.setRefreshing(false);
        renderHeader(st);
        renderBody(st.card.getContext(), st);
    }

    static void dismiss() {
        ActiveState st = active;
        active = null;
        if (st == null) return;
        st.ui.removeCallbacks(st.resetRefreshGuard);
        if (st.overlayHost != null) { UiToast.unregisterOverlayHost(st.overlayHost); st.overlayHost = null; }
        try { if (st.pop.isShowing()) st.pop.dismiss(); }
        catch (IllegalArgumentException ignored) { /* 窗口已分离时安全忽略 */ }
    }

    private static void buildChrome(Context ctx, ActiveState st, View anchor) {
        NativeTheme theme = st.theme;
        SkinRules rules = theme.tokens.rules;
        LinearLayout header = hRow(ctx);
        LinearLayout.LayoutParams hlp = wrapParams(); hlp.bottomMargin = theme.dp(6);
        st.titleTv = makeTv(ctx, theme, "", 13.5f, theme.fg, true);
        st.titleTv.setMaxLines(1); st.titleTv.setEllipsize(TextUtils.TruncateAt.END);
        header.addView(st.titleTv, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        st.refreshTv = makeTv(ctx, theme, UiCopy.refresh(), 12f, theme.fg, false);
        st.refreshTv.setPadding(theme.dp(10), theme.dp(4), theme.dp(10), theme.dp(4));
        float ghostR = theme.dpF(rules.isSoftTonal() ? 999f : 8f);
        GradientDrawable refBg = roundRect(0x00000000, ghostR);
        refBg.setStroke(theme.borderPx(1f), theme.tokens.border);
        st.refreshTv.setBackground(refBg);
        st.refreshTv.setClickable(true); st.refreshTv.setFocusable(true);
        st.refreshTv.setOnClickListener(v -> {
            if (!st.refreshing && st.onRefreshQuota != null) { st.setRefreshing(true); st.onRefreshQuota.run(); }
        });
        LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        rlp.setMarginStart(theme.dp(8));
        header.addView(st.refreshTv, rlp);
        st.card.addView(header, hlp);

        int maxBodyH = computeMaxBodyHeight(ctx, anchor, theme);
        ScrollView scroll = new ScrollView(ctx) {
            @Override protected void onMeasure(int wSpec, int hSpec) {
                int hMode = MeasureSpec.getMode(hSpec), hSize = MeasureSpec.getSize(hSpec);
                int capped = hMode == MeasureSpec.UNSPECIFIED ? maxBodyH : Math.min(hSize, maxBodyH);
                super.onMeasure(wSpec, MeasureSpec.makeMeasureSpec(capped, MeasureSpec.AT_MOST));
            }
        };
        scroll.setOverScrollMode(View.OVER_SCROLL_NEVER);
        scroll.setVerticalScrollBarEnabled(false);
        scroll.addView(st.bodyBox, wrapParams());
        st.card.addView(scroll, wrapParams());

        TextView usageBtn = makeTv(ctx, theme, NativeTheme.t("查看用量"), 12f, theme.tokens.onAccent, false);
        usageBtn.setGravity(Gravity.CENTER);
        usageBtn.setPadding(theme.dp(12), theme.dp(6), theme.dp(12), theme.dp(6));
        usageBtn.setBackground(roundRect(theme.tokens.accentBtn, ghostR));
        usageBtn.setClickable(true); usageBtn.setFocusable(true);
        usageBtn.setOnClickListener(v -> { Runnable open = st.onOpenUsage; dismiss(); if (open != null) open.run(); });
        LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        blp.gravity = Gravity.END; blp.topMargin = theme.dp(8);
        st.card.addView(usageBtn, blp);
        renderHeader(st);
    }

    private static int computeMaxBodyHeight(Context ctx, View anchor, NativeTheme theme) {
        int screenH = ctx.getResources().getDisplayMetrics().heightPixels;
        Rect r = new Rect(); anchor.getWindowVisibleDisplayFrame(r);
        int bottom = r.bottom > 0 ? r.bottom : screenH;
        int[] loc = new int[2]; anchor.getLocationOnScreen(loc);
        return Math.max(theme.dp(140), bottom - (loc[1] + anchor.getHeight()) - theme.dp(120));
    }

    private static LinearLayout hRow(Context ctx) {
        LinearLayout l = new LinearLayout(ctx);
        l.setOrientation(LinearLayout.HORIZONTAL); l.setGravity(Gravity.CENTER_VERTICAL);
        return l;
    }

    private static void renderHeader(ActiveState st) { st.titleTv.setText(resolveHeaderTitle(st.usage, st.quota)); }

    static String resolveHeaderTitle(ContextUsageState usage, ComposerModels.QuotaBrief quota) {
        ComposerModels.QuotaBrief q = quota == null ? ComposerModels.QuotaBrief.EMPTY : quota;
        if (!q.accountLabel().isEmpty()) return UiCopy.localizeQuotaAccountLabel(q.accountLabel());
        if (usage != null && usage.hasDisplayData() && !hasSubscriptionQuota(q)) return NativeTheme.t("当前上下文用量");
        return NativeTheme.isCodex() ? NativeTheme.t("ChatGPT 账户登录 (Codex)") : NativeTheme.t("Google Antigravity 订阅登录");
    }

    static boolean shouldShowEmptyQuotaNotice(ContextUsageState usage, ComposerModels.QuotaBrief quota) {
        return (quota == null || !quota.hasData()) && (usage == null || !usage.hasDisplayData());
    }

    private static boolean hasSubscriptionQuota(ComposerModels.QuotaBrief q) {
        return q != null && (!resolveBuckets(q).isEmpty() || q.credits() >= 0);
    }

    static String formatContextWindowRow(ContextUsageState u) {
        if (u == null) return "—";
        if (u.contextWindow() > 0) return formatTokens(u.contextWindow()) + " (" + u.contextWindow() + ")";
        return u.effectiveCompactLine() > 0 ? NativeTheme.f("未声明（按压缩线 {0} 计）", formatTokens(u.effectiveCompactLine())) : "—";
    }

    static String formatTokens(int tokens) {
        if (tokens < 1000) return String.valueOf(Math.max(0, tokens));
        if (tokens < 9950) return String.format(Locale.ROOT, "%.1fk", tokens / 1000.0);
        if (tokens < 999_500) return Math.round(tokens / 1000.0) + "k";
        return String.format(Locale.ROOT, "%.2fM", tokens / 1_000_000.0);
    }

    static String formatContextHeadline(ContextUsageState u) {
        return ContextUsageFormat.formatPopoverHeadline(u);
    }

    static String formatContextCompactLineRow(ContextUsageState u) {
        return (u != null && u.effectiveCompactLine() > 0) ? formatTokens(u.effectiveCompactLine()) : "—";
    }

    private static void renderBody(Context ctx, ActiveState st) {
        NativeTheme theme = st.theme;
        LinearLayout box = st.bodyBox;
        box.removeAllViews();
        if (st.usage != null && st.usage.hasDisplayData()) addContextSection(ctx, box, theme, st.usage, st.quota.hasData());
        List<ComposerModels.QuotaBucket> rows = resolveBuckets(st.quota);
        int count = Math.min(MAX_BUCKETS, rows.size());
        for (int i = 0; i < count; i++) addBucketRow(ctx, box, theme, rows.get(i), i == count - 1);
        if (count == 0 && st.quota.hasData()) {
            addMutedLine(ctx, box, theme, UiCopy.localizeQuotaSummary(
                st.quota.detail().isEmpty() ? st.quota.shortLabel() : st.quota.detail()), theme.fgSub, 4);
        } else if (shouldShowEmptyQuotaNotice(st.usage, st.quota)) {
            addMutedLine(ctx, box, theme, NativeTheme.t("当前暂无额度或账本统计数据。"), theme.fgMuted, 2);
        }
        if (st.quota.stale()) addMutedLine(ctx, box, theme, NativeTheme.t("订阅额度同步失败，当前显示旧缓存"), theme.warnColor, 4);
        if (st.quota.credits() >= 0) addMutedLine(ctx, box, theme, NativeTheme.f("AI Credits 剩余：{0}", st.quota.credits()), theme.fgMuted, 4);
        if (st.quota.hasData()) {
            addMutedLine(ctx, box, theme, formatUpdatedAgo(st.quota.updatedAtMs()), theme.fgMuted, st.quota.credits() >= 0 ? 2 : 4);
        }
    }

    private static void addContextSection(
        Context ctx, LinearLayout box, NativeTheme theme, ContextUsageState u, boolean hasQuotaBelow
    ) {
        LinearLayout sec = new LinearLayout(ctx);
        sec.setOrientation(LinearLayout.VERTICAL);
        sec.setPadding(theme.dp(10), theme.dp(8), theme.dp(10), theme.dp(8));
        sec.setBackground(roundRect(theme.tokens.bg3, theme.dpF(10f)));
        LinearLayout top = hRow(ctx);
        top.addView(makeTv(ctx, theme, NativeTheme.t("当前上下文"), 12f, theme.fg, true),
            new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        int lvCol = u.level() == ContextUsageState.Level.DANGER ? theme.errColor
            : (u.level() == ContextUsageState.Level.WARN ? theme.warnColor : theme.okColor);
        int valCol = u.compacting() ? theme.warnColor : (u.level() == ContextUsageState.Level.NORMAL ? theme.fg : lvCol);
        TextView val = makeTv(ctx, theme, formatContextHeadline(u), 12f, valCol, false);
        val.setGravity(Gravity.END);
        top.addView(val);
        sec.addView(top, wrapParams());
        if (u.percent() >= 0) {
            LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, Math.max(2, theme.dp(6)));
            tlp.topMargin = theme.dp(6);
            sec.addView(buildProgressTrack(ctx, theme, u.percent(), lvCol), tlp);
        }
        addMutedLine(ctx, sec, theme, NativeTheme.t("窗口上限") + "：" + formatContextWindowRow(u), theme.fgSub, 6);
        addMutedLine(ctx, sec, theme, NativeTheme.t("自动压缩线") + "：" + formatContextCompactLineRow(u), theme.fgMuted, 2);
        LinearLayout.LayoutParams slp = wrapParams();
        if (hasQuotaBelow) slp.bottomMargin = theme.dp(8);
        box.addView(sec, slp);
    }

    private static List<ComposerModels.QuotaBucket> resolveBuckets(ComposerModels.QuotaBrief q) {
        if (q == null) return List.of();
        if (!q.buckets().isEmpty()) return q.buckets();
        List<ComposerModels.QuotaBucket> out = new ArrayList<>(2);
        if (q.fiveHourPct() >= 0.0) out.add(new ComposerModels.QuotaBucket("5h", NativeTheme.t("5 小时"), q.fiveHourPct(), ""));
        if (q.sevenDayPct() >= 0.0) out.add(new ComposerModels.QuotaBucket("7d", NativeTheme.t("每周"), q.sevenDayPct(), ""));
        return out;
    }

    private static void addBucketRow(Context ctx, LinearLayout box, NativeTheme theme, ComposerModels.QuotaBucket b, boolean last) {
        LinearLayout row = hRow(ctx);
        TextView lbl = makeTv(ctx, theme,
            b.label().isEmpty() ? b.key() : UiCopy.localizeQuotaBucketLabel(b.label()), 12f, theme.fg, false);
        lbl.setMaxLines(1); lbl.setEllipsize(TextUtils.TruncateAt.END); lbl.setMinWidth(theme.dp(52));
        LinearLayout.LayoutParams lblLp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lblLp.setMarginEnd(theme.dp(8));
        row.addView(lbl, lblLp);
        long pct = Math.round(Math.max(0.0, b.usedPct()));
        int fillCol = pct >= 90 ? theme.errColor : (pct >= 70 ? theme.warnColor : theme.okColor);
        LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(0, Math.max(2, theme.dp(6)), 1f);
        tlp.setMarginEnd(theme.dp(8));
        row.addView(buildProgressTrack(ctx, theme, (float) b.usedPct(), fillCol), tlp);
        TextView pctTv = makeTv(ctx, theme, NativeTheme.f("已用 {0}%", pct), 12f, theme.fg, false);
        pctTv.setGravity(Gravity.END); pctTv.setMinWidth(theme.dp(32));
        row.addView(pctTv);
        if (!b.resetAt().isEmpty()) {
            TextView rst = makeTv(ctx, theme, NativeTheme.f("{0} 重置", b.resetAt()), 11f, theme.fgMuted, false);
            rst.setMaxLines(1);
            LinearLayout.LayoutParams rstLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            rstLp.setMarginStart(theme.dp(8));
            row.addView(rst, rstLp);
        }
        LinearLayout.LayoutParams rowLp = wrapParams();
        rowLp.topMargin = theme.dp(2); rowLp.bottomMargin = theme.dp(2);
        box.addView(row, rowLp);
    }

    private static LinearLayout buildProgressTrack(Context ctx, NativeTheme theme, float pct, int fillCol) {
        LinearLayout track = new LinearLayout(ctx);
        track.setOrientation(LinearLayout.HORIZONTAL); track.setWeightSum(100f); track.setMinimumWidth(theme.dp(48));
        float radius = theme.dpF(3f);
        track.setBackground(roundRect(theme.tokens.border, radius));
        float clamped = Math.max(0f, Math.min(100f, pct));
        if (clamped > 0f) {
            View fill = new View(ctx); fill.setBackground(roundRect(fillCol, radius));
            track.addView(fill, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, clamped));
        }
        if (clamped < 100f) {
            track.addView(new View(ctx), new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 100f - clamped));
        }
        return track;
    }

    private static void addMutedLine(Context ctx, LinearLayout box, NativeTheme theme, String text, int color, int topMarginDp) {
        if (text == null || text.isEmpty()) return;
        TextView tv = makeTv(ctx, theme, text, 11.5f, color, false);
        tv.setLineSpacing(theme.dpF(2f), 1f);
        LinearLayout.LayoutParams lp = wrapParams();
        if (topMarginDp > 0) lp.topMargin = theme.dp(topMarginDp);
        box.addView(tv, lp);
    }

    private static TextView makeTv(Context ctx, NativeTheme theme, String text, float sp, int color, boolean bold) {
        TextView tv = new TextView(ctx);
        tv.setText(text); tv.setTypeface(bold ? theme.uiBoldTypeface : theme.uiTypeface);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, theme.uiSp(sp)); tv.setTextColor(color);
        tv.setIncludeFontPadding(false);
        return tv;
    }

    private static GradientDrawable roundRect(int color, float radiusPx) {
        GradientDrawable gd = new GradientDrawable(); gd.setColor(color); gd.setCornerRadius(radiusPx); return gd;
    }

    private static LinearLayout.LayoutParams wrapParams() {
        return new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
    }

    private static String formatUpdatedAgo(long updatedAtMs) {
        if (updatedAtMs <= 0L) return NativeTheme.t("额度刚刚更新");
        long agoMin = Math.max(0L, (System.currentTimeMillis() - updatedAtMs) / 60_000L);
        return agoMin < 1L ? NativeTheme.t("额度刚刚更新") : NativeTheme.f("额度更新于 {0} 分钟前（每轮对话后刷新）", agoMin);
    }

    public static boolean isQuotaWarnEnabled(String qbWarnJson) {
        if (qbWarnJson == null || qbWarnJson.trim().isEmpty()) return true;
        try {
            return MiniJson.bool(MiniJson.asObj(MiniJson.parse(qbWarnJson)), "quota", true);
        } catch (RuntimeException ignored) { /* 畸形配置按默认开启处理 */ return true; }
    }

    public static int resolveQuotaWarnThreshold(double pct) {
        if (!Double.isFinite(pct) || pct < 0.0) return 0;
        return pct >= 95.0 ? 95 : (pct >= 80.0 ? 80 : 0);
    }

    public static QuotaWarnResult evaluateQuotaWarnings(
        String qbWarnJson, String qbWarnedJson, ComposerModels.QuotaBrief quota
    ) {
        Map<String, Integer> warned = new LinkedHashMap<>();
        if (qbWarnedJson != null && !qbWarnedJson.trim().isEmpty()) {
            try {
                for (Map.Entry<String, Object> e : MiniJson.asObj(MiniJson.parse(qbWarnedJson)).entrySet()) {
                    if (e.getKey() != null && e.getValue() instanceof Number n) warned.put(e.getKey(), n.intValue());
                }
            } catch (RuntimeException ignored) { /* 读取失败回落空表 */ }
        }
        if (!isQuotaWarnEnabled(qbWarnJson) || quota == null || !quota.hasData()) {
            return new QuotaWarnResult("", JsonWriter.stringify(warned));
        }
        StringBuilder say = new StringBuilder();
        for (ComposerModels.QuotaBucket b : resolveBuckets(quota)) {
            int lv = resolveQuotaWarnThreshold(b.usedPct());
            if (lv <= 0) continue;
            String key = (b.key().isEmpty() ? b.label() : b.key()) + ":" + b.resetAt();
            if (warned.getOrDefault(key, 0) >= lv) continue;
            warned.put(key, lv);
            if (say.length() > 0) say.append('\n');
            String label = b.label().isEmpty() ? b.key() : b.label();
            say.append(label).append(" · ").append(NativeTheme.f("已用 {0}%", Math.round(b.usedPct())));
            if (!b.resetAt().isEmpty()) say.append(" · ").append(NativeTheme.f("{0} 重置", b.resetAt()));
        }
        while (warned.size() > 40) {
            Iterator<String> it = warned.keySet().iterator();
            if (!it.hasNext()) break;
            it.next(); it.remove();
        }
        return new QuotaWarnResult(say.toString(), JsonWriter.stringify(warned));
    }
}
