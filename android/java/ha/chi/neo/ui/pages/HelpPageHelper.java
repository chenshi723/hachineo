package ha.chi.neo.ui.pages;

import android.content.Context;
import android.graphics.drawable.GradientDrawable;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;
import ha.chi.neo.ui.model.HelpDocModel;
import ha.chi.neo.ui.theme.NativeFontLoader;
import ha.chi.neo.ui.theme.NativeTheme;
import ha.chi.neo.ui.theme.SkinPageMetrics;
import ha.chi.neo.ui.theme.ThemeIcons;
import ha.chi.neo.ui.widgets.NativeMarkdownListHelper;
import ha.chi.neo.ui.widgets.PageShellKit;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.function.Consumer;

/** 帮助页分区内容构建与资源读取辅助（从 HelpPageView 拆分，保持单文件 <= 450 行）。 */
final class HelpPageHelper {
    static final int MP = ViewGroup.LayoutParams.MATCH_PARENT;
    static final int WC = ViewGroup.LayoutParams.WRAP_CONTENT;

    private HelpPageHelper() {}

    static void addStepsView(
        Context ctx,
        NativeTheme theme,
        LinearLayout parent,
        List<HelpDocModel.StepItem> steps,
        Consumer<String> onLink
    ) {
        LinearLayout list = box(ctx, LinearLayout.VERTICAL);
        for (int i = 0; i < steps.size(); i++) {
            HelpDocModel.StepItem st = steps.get(i);
            boolean last = i == steps.size() - 1;
            LinearLayout row = box(ctx, LinearLayout.HORIZONTAL);
            row.setBaselineAligned(false);
            LinearLayout rail = box(ctx, LinearLayout.VERTICAL);
            rail.setGravity(Gravity.CENTER_HORIZONTAL);

            TextView num = makeTv(ctx, theme, 12.5f, true, theme.accent, String.valueOf(st.number()));
            num.setTypeface(theme.monoTypeface);
            num.setFontFeatureSettings(NativeFontLoader.MONO_FONT_FEATURE_SETTINGS);
            num.setGravity(Gravity.CENTER);
            GradientDrawable ring = new GradientDrawable();
            ring.setColor(SkinPageMetrics.pageBgColor(theme.tokens, theme.dark));
            ring.setCornerRadius(theme.dpF(999f));
            ring.setStroke(theme.borderPx(1.5f), theme.accent);
            num.setBackground(ring);
            rail.addView(num, lp(theme.dp(26), theme.dp(26)));

            if (!last) {
                View ln = new View(ctx);
                ln.setBackgroundColor(theme.divider);
                rail.addView(ln, llp(theme.borderPx(1.5f), 0, 0, theme.dp(4), 0, 0, 1f));
            }
            row.addView(rail, llp(theme.dp(28), MP, 0, theme.dp(2), theme.dp(12), 0));

            LinearLayout col = box(ctx, LinearLayout.VERTICAL);
            col.addView(makeTv(ctx, theme, 14.5f, true, theme.fg, st.title()), lp(MP, WC));
            if (!st.description().isEmpty()) {
                NativeMarkdownListHelper.renderInto(ctx, theme, col, st.description(), onLink);
            }
            row.addView(col, llp(0, WC, 0, 0, 0, theme.dp(last ? 4 : 12), 1f));
            list.addView(row, lp(MP, WC));
        }
        parent.addView(list, llp(MP, WC, 0, theme.dp(4), 0, theme.dp(8)));
    }

    static void addLegendView(
        Context ctx,
        NativeTheme theme,
        LinearLayout parent,
        List<HelpDocModel.LegendItem> items,
        boolean wideMode
    ) {
        int cols = wideMode ? 2 : 1;
        LinearLayout grid = box(ctx, LinearLayout.VERTICAL);
        for (int i = 0; i < items.size(); i += cols) {
            LinearLayout row = box(ctx, LinearLayout.HORIZONTAL);
            for (int c = 0; c < cols; c++) {
                if (i + c >= items.size()) {
                    row.addView(new View(ctx), llp(0, 1, c > 0 ? theme.dp(8) : 0, 0, 0, 0, 1f));
                    continue;
                }
                HelpDocModel.LegendItem it = items.get(i + c);
                LinearLayout card = box(ctx, LinearLayout.HORIZONTAL);
                card.setGravity(Gravity.CENTER_VERTICAL);
                card.setBaselineAligned(false);
                PageShellKit.applyCardChrome(card, theme, new GradientDrawable(), 11, 9);

                FrameLayout icoBox = new FrameLayout(ctx);
                GradientDrawable icoBg = new GradientDrawable();
                icoBg.setColor(SkinPageMetrics.sectionIconBgColor(theme.tokens, theme.accent));
                icoBg.setCornerRadius(theme.dpF(SkinPageMetrics.sectionIconCornerDp(theme.tokens.rules)));
                icoBox.setBackground(icoBg);

                ImageView iv = new ImageView(ctx);
                iv.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
                ThemeIcons.applyTo(iv, it.iconName(), theme.accent);
                icoBox.addView(iv, new FrameLayout.LayoutParams(theme.dp(18), theme.dp(18), Gravity.CENTER));
                card.addView(icoBox, llp(theme.dp(34), theme.dp(34), 0, 0, theme.dp(10), 0));

                LinearLayout txt = box(ctx, LinearLayout.VERTICAL);
                txt.addView(makeTv(ctx, theme, 14f, true, theme.fg, it.title()), lp(MP, WC));
                if (!it.description().isEmpty()) {
                    txt.addView(
                        makeTv(ctx, theme, 12f, false, theme.tokens.fg3Decor, it.description()),
                        llp(MP, WC, 0, theme.dp(2), 0, 0));
                }
                card.addView(txt, new LinearLayout.LayoutParams(0, WC, 1f));
                row.addView(card, llp(0, WC, c > 0 ? theme.dp(8) : 0, 0, 0, 0, 1f));
            }
            grid.addView(row, llp(MP, WC, 0, 0, 0, theme.dp(8)));
        }
        parent.addView(grid, llp(MP, WC, 0, theme.dp(6), 0, theme.dp(6)));
    }

    static void addIssuesView(
        Context ctx,
        NativeTheme theme,
        LinearLayout parent,
        List<HelpDocModel.IssueItem> issues,
        Consumer<String> onLink
    ) {
        for (HelpDocModel.IssueItem it : issues) {
            LinearLayout card = box(ctx, LinearLayout.VERTICAL);
            PageShellKit.applyCardChrome(card, theme, new GradientDrawable(), 12, 8);

            LinearLayout head = box(ctx, LinearLayout.HORIZONTAL);
            head.setGravity(Gravity.CENTER_VERTICAL);
            head.setBaselineAligned(false);
            head.setClickable(true);
            head.setFocusable(true);
            head.setPadding(0, theme.dp(2), 0, theme.dp(2));
            head.addView(
                new PageShellKit.StatusPill(ctx, theme, it.statusKind(), it.status(), false),
                llp(WC, WC, 0, 0, theme.dp(8), 0));
            head.addView(makeTv(ctx, theme, 14f, true, theme.fg, it.title()), new LinearLayout.LayoutParams(0, WC, 1f));
            head.addView(
                makeTv(ctx, theme, 11.5f, false, theme.tokens.fg3Decor, it.vendor()),
                llp(WC, WC, theme.dp(8), 0, theme.dp(6), 0));

            ImageView chev = new ImageView(ctx);
            chev.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
            ThemeIcons.applyTo(chev, "ic_chev_right", theme.fgSub);
            head.addView(chev, lp(theme.dp(16), theme.dp(16)));
            card.addView(head, lp(MP, WC));

            LinearLayout detail = box(ctx, LinearLayout.VERTICAL);
            detail.setPadding(0, theme.dp(8), 0, theme.dp(2));
            detail.setVisibility(View.GONE);
            card.addView(detail, lp(MP, WC));

            boolean[] st = { false, false };
            head.setOnClickListener(v -> {
                st[0] = !st[0];
                if (st[0] && !st[1]) {
                    st[1] = true;
                    NativeMarkdownListHelper.renderInto(ctx, theme, detail, it.bodyMarkdown(), onLink);
                }
                detail.setVisibility(st[0] ? View.VISIBLE : View.GONE);
                ThemeIcons.applyTo(chev, st[0] ? "ic_chev_down" : "ic_chev_right", theme.fgSub);
            });
            parent.addView(card, llp(MP, WC, 0, 0, 0, theme.dp(7)));
        }
    }

    static boolean hasQrAsset(Context ctx) {
        try (InputStream in = ctx.getAssets().open(HelpDocModel.QQ_QR_ASSET)) {
            return in != null;
        } catch (Exception ignored) {
            return false;
        }
    }

    static TextView makeLinkTv(Context ctx, NativeTheme theme, String label, String url, CenterPageHost host) {
        TextView tv = makeTv(ctx, theme, 13f, false, theme.accent, label);
        tv.setSingleLine(true);
        tv.setClickable(true);
        tv.setFocusable(true);
        tv.setPadding(theme.dp(3), theme.dp(4), theme.dp(3), theme.dp(4));
        tv.setOnClickListener(v -> {
            if (host != null) host.openExternalUrl(url);
        });
        return tv;
    }

    static TextView makeTv(Context ctx, NativeTheme theme, float sp, boolean bold, int col, String text) {
        TextView tv = new TextView(ctx);
        tv.setIncludeFontPadding(false);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, theme.uiSp(sp));
        tv.setTypeface(bold ? theme.uiBoldTypeface : theme.uiTypeface);
        tv.setTextColor(col);
        tv.setText(text == null ? "" : text);
        return tv;
    }

    static View makeDivider(Context ctx, NativeTheme theme) {
        View d = new View(ctx);
        d.setBackgroundColor(theme.divider);
        d.setLayoutParams(llp(MP, theme.borderPx(1f), 0, theme.dp(8), 0, 0));
        return d;
    }

    static HorizontalScrollView wrapHScroll(Context ctx, View child) {
        HorizontalScrollView hsv = new HorizontalScrollView(ctx);
        hsv.setHorizontalScrollBarEnabled(false);
        hsv.setOverScrollMode(View.OVER_SCROLL_NEVER);
        hsv.addView(child, new FrameLayout.LayoutParams(WC, WC));
        return hsv;
    }

    static LinearLayout box(Context ctx, int orient) {
        LinearLayout l = new LinearLayout(ctx);
        l.setOrientation(orient);
        return l;
    }

    static LinearLayout.LayoutParams lp(int w, int h) {
        return new LinearLayout.LayoutParams(w, h);
    }

    static LinearLayout.LayoutParams llp(int w, int h, int ms, int mt, int me, int mb) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(w, h);
        lp.setMarginStart(ms);
        lp.topMargin = mt;
        lp.setMarginEnd(me);
        lp.bottomMargin = mb;
        return lp;
    }

    static LinearLayout.LayoutParams llp(int w, int h, int ms, int mt, int me, int mb, float wt) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(w, h, wt);
        lp.setMarginStart(ms);
        lp.topMargin = mt;
        lp.setMarginEnd(me);
        lp.bottomMargin = mb;
        return lp;
    }

    static String readHelpAsset(Context ctx, String path, String docLang) throws IOException {
        try {
            return readAssetUtf8(ctx, path);
        } catch (IOException primary) {
            if (docLang != null && docLang.startsWith("zh") && !"app/web/help/zh.md".equals(path)) {
                try {
                    return readAssetUtf8(ctx, "app/web/help/zh.md");
                } catch (IOException ignored) { /* 回落英文 */ }
            }
            if (!"app/web/help/en.md".equals(path)) {
                return readAssetUtf8(ctx, "app/web/help/en.md");
            }
            throw primary;
        }
    }

    private static String readAssetUtf8(Context ctx, String path) throws IOException {
        try (InputStream in = ctx.getAssets().open(path)) {
            ByteArrayOutputStream out = new ByteArrayOutputStream(16384);
            byte[] buf = new byte[8192];
            for (int n; (n = in.read(buf)) > 0; ) {
                out.write(buf, 0, n);
            }
            return new String(out.toByteArray(), StandardCharsets.UTF_8);
        }
    }
}
