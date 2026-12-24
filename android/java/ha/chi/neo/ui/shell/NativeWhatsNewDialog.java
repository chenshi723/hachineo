package ha.chi.neo.ui.shell;

import android.app.Activity;
import android.app.Dialog;
import android.content.Context;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.text.TextUtils;
import android.util.DisplayMetrics;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import ha.chi.neo.ui.model.WhatsNewDoc;
import ha.chi.neo.ui.theme.NativeFontLoader;
import ha.chi.neo.ui.theme.NativeTheme;
import ha.chi.neo.ui.theme.SkinRules;
import ha.chi.neo.ui.theme.SkinVisuals;
import ha.chi.neo.ui.theme.ThemeDialogHelper;
import ha.chi.neo.ui.theme.ThemeIcons;
import ha.chi.neo.ui.theme.ThemeTokens;

import java.util.List;
import java.util.function.Consumer;

/**
 * 原生更新说明弹窗（对齐 4 套皮肤 × 深浅 8 套主题、自定义字体与零 GC 富文本行内代码胶囊）。
 */
public final class NativeWhatsNewDialog {
    private NativeWhatsNewDialog() {}

    /** 纯 JVM 可测卡片底色：浅色贴合画布，深色采用抬升一层 bg2。 */
    public static int resolveCardBgColor(ThemeTokens tokens, boolean dark) {
        if (tokens == null) return dark ? 0xFF1F1E1D : 0xFFFAF9F5;
        return dark ? tokens.bg2 : tokens.bg;
    }

    /** 纯 JVM 可测首段摘要卡底色：始终与主卡片拉开一层表面层次。 */
    public static int resolveLeadBgColor(ThemeTokens tokens, boolean dark) {
        if (tokens == null) return dark ? 0xFF2F2E2B : 0xFFF3F1EA;
        return dark ? tokens.bg3 : tokens.bg2;
    }

    /** 纯 JVM 可测版本胶囊与顶栏徽章前景：确保在 accentSoft 底上达到 WCAG AA（>= 4.5:1）。 */
    public static int resolvePillFgColor(ThemeTokens tokens) {
        if (tokens == null) return 0xFF29261F;
        if (ThemeTokens.contrastRatio(tokens.accent, tokens.accentSoft) >= 4.5) return tokens.accent;
        if (ThemeTokens.contrastRatio(tokens.accentBtn, tokens.accentSoft) >= 4.5) return tokens.accentBtn;
        if (!tokens.rules.isSoftTonal() && ThemeTokens.contrastRatio(tokens.inlineCodeFg, tokens.accentSoft) >= 4.5) {
            return tokens.inlineCodeFg;
        }
        return tokens.onSc;
    }

    public static Dialog show(
        Activity act, NativeTheme theme, String rawJson, Runnable onOpenChangelog, Runnable onShown
    ) {
        return show(act, theme, rawJson, onOpenChangelog, null, onShown);
    }

    public static Dialog show(
        Activity act, NativeTheme theme, String rawJson,
        Runnable onOpenChangelog, Runnable onOpenCommunity, Runnable onShown
    ) {
        if (act == null || act.isFinishing() || act.isDestroyed()) return null;
        List<WhatsNewDoc.Release> releases = WhatsNewDoc.parseJson(rawJson);
        if (releases.isEmpty()) return null;
        NativeTheme t = theme != null ? theme : NativeTheme.defaultTheme(act);
        SkinRules rules = t.tokens.rules;
        DisplayMetrics dm = act.getResources().getDisplayMetrics();
        int dialogWidth = Math.min(dm.widthPixels - t.dp(32), t.dp(540));
        int maxDialogH = Math.max(t.dp(260), Math.min(Math.round(dm.heightPixels * 0.82f), t.dp(720)));
        int pillFg = resolvePillFgColor(t.tokens);

        Dialog dialog = new Dialog(act, ThemeDialogHelper.resolveNoAnimDialogTheme(act, t.dark));
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);
        dialog.setCancelable(true);
        dialog.setCanceledOnTouchOutside(true);

        BoundedScrollView scroll = new BoundedScrollView(act);
        scroll.setOverScrollMode(View.OVER_SCROLL_NEVER);
        scroll.setVerticalScrollBarEnabled(true);
        scroll.setScrollbarFadingEnabled(true);

        CardLayout root = new CardLayout(act, scroll, maxDialogH, t.dp(140));
        GradientDrawable cardBg = new GradientDrawable();
        cardBg.setColor(resolveCardBgColor(t.tokens, t.dark));
        cardBg.setCornerRadius(t.dpF(rules.isSoftTonal() ? 22f : 16f));
        cardBg.setStroke(t.borderPx(1f), t.tokens.borderSubtle);
        root.setBackground(cardBg);
        root.setClipToOutline(true);
        ThemeDialogHelper.applyLowElevation(root, t.dpF(10f),
            SkinVisuals.cardShadowColor(rules, t.dark));

        String singleVer = releases.size() == 1 ? releases.get(0).version() : "";
        root.addView(buildHeader(act, t, singleVer, pillFg, dialogWidth, dialog::dismiss),
            new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        root.addView(NativeWhatsNewBlocksHelper.makeDivider(act, t, 0, 0));

        LinearLayout body = new LinearLayout(act);
        body.setOrientation(LinearLayout.VERTICAL);
        body.setPadding(t.dp(20), t.dp(16), t.dp(20), t.dp(20));
        Consumer<String> linkHandler = url -> NativeWhatsNewBlocksHelper.openExternalLink(act, url);
        NativeWhatsNewBlocksHelper.populateBody(act, t, body, releases, pillFg, linkHandler);
        scroll.addView(body, new ViewGroup.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        root.addView(scroll, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        root.addView(NativeWhatsNewBlocksHelper.makeDivider(act, t, 0, 0));
        root.addView(buildFooter(act, t, dialog, onOpenChangelog, onOpenCommunity),
            new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        dialog.setContentView(root);
        Window w = dialog.getWindow();
        if (w != null) {
            w.setBackgroundDrawableResource(android.R.color.transparent);
            w.setLayout(dialogWidth, WindowManager.LayoutParams.WRAP_CONTENT);
            w.setDimAmount(t.dark ? 0.48f : (rules.isMinimal() ? 0.18f : 0.28f));
        }
        ThemeDialogHelper.softenDetailDialog(dialog, t);
        try {
            ThemeDialogHelper.showZeroAnim(dialog);
        } catch (WindowManager.BadTokenException e) {
            return null;
        }
        if (onShown != null) onShown.run();
        return dialog;
    }

    private static View buildHeader(
        Activity act, NativeTheme t, String singleVer, int pillFg, int dialogWidth, Runnable onDismiss
    ) {
        LinearLayout header = new LinearLayout(act);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        header.setPaddingRelative(t.dp(20), t.dp(15), t.dp(12), t.dp(13));

        FrameLayout badge = new FrameLayout(act);
        GradientDrawable badgeBg = new GradientDrawable();
        badgeBg.setColor(t.accentSoft);
        badgeBg.setCornerRadius(t.dpF(10f));
        badge.setBackground(badgeBg);
        ImageView icon = new ImageView(act);
        icon.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
        ThemeIcons.applyTo(icon, "ic_changelog", pillFg);
        badge.addView(icon, new FrameLayout.LayoutParams(t.dp(17), t.dp(17), Gravity.CENTER));
        header.addView(badge, new LinearLayout.LayoutParams(t.dp(32), t.dp(32)));

        LinearLayout titleWrap = new LinearLayout(act);
        titleWrap.setOrientation(LinearLayout.HORIZONTAL);
        titleWrap.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams twLp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        twLp.setMarginStart(t.dp(10));
        twLp.setMarginEnd(t.dp(8));

        boolean hasPill = singleVer != null && !singleVer.isEmpty();
        TextView title = new TextView(act);
        title.setText(NativeTheme.t("更新说明"));
        title.setTextColor(t.fg);
        title.setTypeface(t.uiBoldTypeface);
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, uiFontSp(17f));
        title.setIncludeFontPadding(false);
        title.setSingleLine(true);
        title.setEllipsize(TextUtils.TruncateAt.END);
        if (hasPill) title.setMaxWidth(Math.max(t.dp(96), dialogWidth - t.dp(190)));
        titleWrap.addView(title, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        if (hasPill) {
            TextView pill = NativeWhatsNewBlocksHelper.buildVersionPill(act, t, singleVer, pillFg);
            LinearLayout.LayoutParams pLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            pLp.setMarginStart(t.dp(8));
            titleWrap.addView(pill, pLp);
        }
        header.addView(titleWrap, twLp);

        ImageView closeBtn = new ImageView(act);
        int cp = t.dp(7);
        closeBtn.setPadding(cp, cp, cp, cp);
        closeBtn.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
        closeBtn.setContentDescription(NativeTheme.t("关闭"));
        closeBtn.setClickable(true);
        closeBtn.setFocusable(true);
        closeBtn.setStateListAnimator(null);
        ThemeIcons.applyTo(closeBtn, "ic_close", t.fgSub);
        closeBtn.setOnClickListener(v -> onDismiss.run());
        header.addView(closeBtn, new LinearLayout.LayoutParams(t.dp(34), t.dp(34)));
        return header;
    }

    private static View buildFooter(
        Activity act, NativeTheme t, Dialog dialog, Runnable onOpenChangelog, Runnable onOpenCommunity
    ) {
        SkinRules rules = t.tokens.rules;
        float btnRadius = t.dpF(rules.isSoftTonal() ? 999f : 10f);
        LinearLayout footer = new LinearLayout(act);
        footer.setOrientation(LinearLayout.HORIZONTAL);
        footer.setGravity(Gravity.END | Gravity.CENTER_VERTICAL);
        footer.setPadding(t.dp(18), t.dp(12), t.dp(18), t.dp(12));

        if (onOpenCommunity != null || onOpenChangelog != null) {
            HorizontalScrollView secScroll = new HorizontalScrollView(act);
            secScroll.setHorizontalScrollBarEnabled(false);
            secScroll.setOverScrollMode(View.OVER_SCROLL_NEVER);
            secScroll.setFillViewport(true);
            LinearLayout secRow = new LinearLayout(act);
            secRow.setOrientation(LinearLayout.HORIZONTAL);
            secRow.setGravity(Gravity.END | Gravity.CENTER_VERTICAL);
            if (onOpenCommunity != null) {
                TextView commBtn = makeGhostFooterBtn(act, t, btnRadius, NativeTheme.t("交流与反馈"), () -> {
                    dialog.dismiss(); onOpenCommunity.run();
                });
                LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                if (onOpenChangelog != null) clp.setMarginEnd(t.dp(8));
                secRow.addView(commBtn, clp);
            }
            if (onOpenChangelog != null) {
                secRow.addView(makeGhostFooterBtn(act, t, btnRadius, NativeTheme.t("更新日志"), () -> {
                    dialog.dismiss(); onOpenChangelog.run();
                }));
            }
            secScroll.addView(secRow, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
            LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
            slp.setMarginEnd(t.dp(10));
            footer.addView(secScroll, slp);
        }

        TextView okBtn = new TextView(act);
        okBtn.setText(NativeTheme.t("知道了"));
        okBtn.setTextColor(t.tokens.onAccent);
        okBtn.setTypeface(t.uiBoldTypeface);
        okBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, uiFontSp(13.5f));
        okBtn.setIncludeFontPadding(false);
        okBtn.setGravity(Gravity.CENTER);
        okBtn.setMinWidth(t.dp(88));
        okBtn.setPadding(t.dp(20), t.dp(9), t.dp(20), t.dp(9));
        GradientDrawable okBg = new GradientDrawable();
        okBg.setColor(t.tokens.accentBtn);
        okBg.setCornerRadius(btnRadius);
        okBtn.setBackground(okBg);
        okBtn.setClickable(true);
        okBtn.setFocusable(true);
        okBtn.setStateListAnimator(null);
        okBtn.setOnClickListener(v -> dialog.dismiss());
        footer.addView(okBtn, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        return footer;
    }

    private static TextView makeGhostFooterBtn(
        Activity act, NativeTheme t, float btnRadius, String label, Runnable onClick
    ) {
        TextView btn = new TextView(act);
        btn.setText(label);
        btn.setTextColor(t.fgSub);
        btn.setTypeface(t.uiTypeface);
        btn.setTextSize(TypedValue.COMPLEX_UNIT_SP, uiFontSp(13.5f));
        btn.setIncludeFontPadding(false);
        btn.setSingleLine(true);
        btn.setGravity(Gravity.CENTER);
        btn.setPadding(t.dp(13), t.dp(9), t.dp(13), t.dp(9));
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(Color.TRANSPARENT);
        bg.setCornerRadius(btnRadius);
        bg.setStroke(t.borderPx(1f), t.tokens.borderSubtle);
        btn.setBackground(bg);
        btn.setClickable(true);
        btn.setFocusable(true);
        btn.setStateListAnimator(null);
        btn.setOnClickListener(v -> onClick.run());
        return btn;
    }

    private static float uiFontSp(float cssPx) {
        return cssPx * NativeFontLoader.uiFontSizeAdjust();
    }

    private static final class BoundedScrollView extends ScrollView {
        private int maxHeightPx = Integer.MAX_VALUE;
        BoundedScrollView(Context ctx) { super(ctx); }
        void setMaxHeightPx(int px) { maxHeightPx = Math.max(1, px); }

        @Override protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
            int cap = maxHeightPx;
            if (MeasureSpec.getMode(heightMeasureSpec) != MeasureSpec.UNSPECIFIED) {
                cap = Math.min(cap, MeasureSpec.getSize(heightMeasureSpec));
            }
            super.onMeasure(widthMeasureSpec, MeasureSpec.makeMeasureSpec(cap, MeasureSpec.AT_MOST));
        }
    }

    private static final class CardLayout extends LinearLayout {
        private final BoundedScrollView scrollView;
        private final int maxHeightPx;
        private final int minScrollPx;

        CardLayout(Context ctx, BoundedScrollView scrollView, int maxHeightPx, int minScrollPx) {
            super(ctx);
            setOrientation(VERTICAL);
            this.scrollView = scrollView;
            this.maxHeightPx = maxHeightPx;
            this.minScrollPx = minScrollPx;
        }

        @Override protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
            int capH = maxHeightPx;
            if (MeasureSpec.getMode(heightMeasureSpec) != MeasureSpec.UNSPECIFIED) {
                capH = Math.min(capH, MeasureSpec.getSize(heightMeasureSpec));
            }
            int w = MeasureSpec.getSize(widthMeasureSpec);
            int childWSpec = MeasureSpec.makeMeasureSpec(Math.max(0, w - getPaddingLeft() - getPaddingRight()),
                MeasureSpec.getMode(widthMeasureSpec));
            int fixedH = getPaddingTop() + getPaddingBottom();
            for (int i = 0, n = getChildCount(); i < n; i++) {
                View c = getChildAt(i);
                if (c == scrollView || c.getVisibility() == GONE) continue;
                ViewGroup.LayoutParams lp = c.getLayoutParams();
                int vm = lp instanceof MarginLayoutParams m ? (m.topMargin + m.bottomMargin) : 0;
                int hm = lp instanceof MarginLayoutParams m ? (m.leftMargin + m.rightMargin) : 0;
                int lpH = lp != null ? lp.height : ViewGroup.LayoutParams.WRAP_CONTENT;
                int lpW = lp != null ? lp.width : ViewGroup.LayoutParams.MATCH_PARENT;
                int avail = Math.max(0, capH - vm);
                int childHSpec = MeasureSpec.makeMeasureSpec(lpH >= 0 ? Math.min(avail, lpH) : avail,
                    lpH >= 0 ? MeasureSpec.EXACTLY : MeasureSpec.AT_MOST);
                c.measure(getChildMeasureSpec(childWSpec, hm, lpW), childHSpec);
                fixedH += c.getMeasuredHeight() + vm;
            }
            scrollView.setMaxHeightPx(Math.max(minScrollPx, capH - fixedH));
            super.onMeasure(widthMeasureSpec, MeasureSpec.makeMeasureSpec(capH, MeasureSpec.AT_MOST));
        }
    }
}
