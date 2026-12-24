package ha.chi.neo.ui.shell;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.TextView;

import ha.chi.neo.NativeHostBridge;
import ha.chi.neo.ui.model.InlineSpan;
import ha.chi.neo.ui.model.WhatsNewDoc;
import ha.chi.neo.ui.theme.NativeFontLoader;
import ha.chi.neo.ui.theme.NativeTheme;
import ha.chi.neo.ui.widgets.ParagraphBindHelper;
import ha.chi.neo.ui.widgets.ParagraphTextView;
import ha.chi.neo.ui.widgets.RichTextFormatter;
import ha.chi.neo.ui.widgets.UserBubbleHelper;

import java.util.List;
import java.util.function.Consumer;

/**
 * 原生更新说明弹窗的 Markdown 块级渲染辅助类（复用 ParagraphTextView + RichTextFormatter 零 GC 胶囊）。
 */
final class NativeWhatsNewBlocksHelper {
    private NativeWhatsNewBlocksHelper() {}

    static TextView buildVersionPill(Context ctx, NativeTheme t, String version, int pillFg) {
        TextView tv = new TextView(ctx);
        tv.setText("v" + version);
        tv.setTextColor(pillFg);
        tv.setTypeface(t.monoTypeface);
        tv.setFontFeatureSettings(NativeFontLoader.MONO_FONT_FEATURE_SETTINGS);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, t.uiSp(11.5f));
        tv.setIncludeFontPadding(false);
        tv.setSingleLine(true);
        tv.setPadding(t.dp(8), t.dp(3), t.dp(8), t.dp(3));
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(t.accentSoft);
        bg.setCornerRadius(t.dpF(999f));
        tv.setBackground(bg);
        return tv;
    }

    static View makeDivider(Context ctx, NativeTheme t, int topDp, int botDp) {
        View v = new View(ctx);
        v.setBackgroundColor(t.divider);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, t.borderPx(1f));
        lp.topMargin = t.dp(topDp);
        lp.bottomMargin = t.dp(botDp);
        v.setLayoutParams(lp);
        return v;
    }

    static void openExternalLink(Activity act, String url) {
        if (act == null || url == null || url.isEmpty()) return;
        if (!(url.startsWith("https://") || url.startsWith("http://")) || NativeHostBridge.isGatewayUrl(url)) return;
        try { act.startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(url))); }
        catch (RuntimeException ignored) { /* 无可用外部浏览器时静默忽略 */ }
    }

    static void populateBody(
        Activity act, NativeTheme t, LinearLayout body,
        List<WhatsNewDoc.Release> releases, int pillFg, Consumer<String> onLink
    ) {
        int bodyLhPx = RichTextFormatter.computeLineHeightPx(
            t, t.bodySp, RichTextFormatter.cssLineHeightRatio(t.useSerif));
        boolean multi = releases.size() > 1;
        for (int ri = 0; ri < releases.size(); ri++) {
            WhatsNewDoc.Release rel = releases.get(ri);
            if (ri > 0) body.addView(makeDivider(act, t, 18, 16));
            if (multi && !rel.version().isEmpty()) {
                LinearLayout vRow = new LinearLayout(act);
                vRow.setOrientation(LinearLayout.HORIZONTAL);
                vRow.addView(buildVersionPill(act, t, rel.version(), pillFg));
                LinearLayout.LayoutParams vlp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                vlp.bottomMargin = t.dp(10);
                body.addView(vRow, vlp);
            }
            List<WhatsNewDoc.Block> blocks = rel.blocks();
            for (int bi = 0; bi < blocks.size(); bi++) {
                WhatsNewDoc.Block b = blocks.get(bi);
                switch (b.kind()) {
                    case PARAGRAPH -> addParagraph(act, t, body, b, bi == 0, bodyLhPx, onLink);
                    case HEADING -> addHeading(act, t, body, b, bi == 0, onLink);
                    case BULLET, ORDERED -> addListItem(act, t, body, b, bodyLhPx, onLink);
                    case QUOTE -> addQuote(act, t, body, b, bodyLhPx, onLink);
                    case CODE -> addCodeBlock(act, t, body, b);
                    case DIVIDER -> body.addView(makeDivider(act, t, 10, 10));
                }
            }
        }
    }

    private static void addParagraph(
        Context ctx, NativeTheme t, LinearLayout parent, WhatsNewDoc.Block b,
        boolean lead, int bodyLhPx, Consumer<String> onLink
    ) {
        ParagraphTextView tv = buildRichView(ctx, t, b.text(), b.spans(), t.bodySp, bodyLhPx,
            t.fg, t.readTypeface, onLink);
        if (lead) {
            LinearLayout card = new LinearLayout(ctx);
            card.setOrientation(LinearLayout.VERTICAL);
            card.setPadding(t.dp(14), t.dp(11), t.dp(14), t.dp(11));
            GradientDrawable bg = new GradientDrawable();
            bg.setColor(NativeWhatsNewDialog.resolveLeadBgColor(t.tokens, t.dark));
            bg.setCornerRadius(t.dpF(12f));
            bg.setStroke(t.borderPx(1f), t.tokens.borderSubtle);
            card.setBackground(bg);
            card.addView(tv, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            lp.bottomMargin = t.dp(8);
            parent.addView(card, lp);
        } else {
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            lp.topMargin = t.dp(6);
            lp.bottomMargin = t.dp(6);
            parent.addView(tv, lp);
        }
    }

    private static void addHeading(
        Context ctx, NativeTheme t, LinearLayout parent, WhatsNewDoc.Block b, boolean first, Consumer<String> onLink
    ) {
        int lv = b.level();
        float em = lv <= 1 ? 1.16f : (lv == 2 ? 1.07f : 1.01f);
        float cssSp = t.bodySp * em;
        int lhPx = RichTextFormatter.computeLineHeightPx(t, cssSp, 1.35f);
        ParagraphTextView tv = buildRichView(ctx, t, b.text(), b.spans(), cssSp, lhPx,
            t.fg, t.readBoldTypeface, onLink);
        if (lv <= 2) {
            LinearLayout row = new LinearLayout(ctx);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);
            View accentBar = new View(ctx);
            GradientDrawable barBg = new GradientDrawable();
            barBg.setColor(t.accent);
            barBg.setCornerRadius(t.dpF(1.5f));
            accentBar.setBackground(barBg);
            LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(t.dp(3), t.dp(14));
            blp.setMarginEnd(t.dp(8));
            row.addView(accentBar, blp);
            row.addView(tv, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            lp.topMargin = first ? 0 : t.dp(16);
            lp.bottomMargin = t.dp(7);
            parent.addView(row, lp);
        } else {
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            lp.topMargin = first ? 0 : t.dp(12);
            lp.bottomMargin = t.dp(5);
            parent.addView(tv, lp);
        }
    }

    private static void addListItem(
        Context ctx, NativeTheme t, LinearLayout parent, WhatsNewDoc.Block b, int bodyLhPx, Consumer<String> onLink
    ) {
        LinearLayout row = new LinearLayout(ctx);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setBaselineAligned(false);
        row.setGravity(Gravity.START);
        int startPad = b.indent() > 0 ? t.dp(b.indent() * 18) : 0;
        row.setPaddingRelative(startPad, 0, 0, 0);

        TextView markerView = new TextView(ctx);
        LinearLayout.LayoutParams mlp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        markerView.setLayoutParams(mlp);
        ParagraphBindHelper.MarkerState ms = new ParagraphBindHelper.MarkerState();
        ParagraphBindHelper.bindMarker(markerView, ms, t, "list", false, b.marker(), false, b.indent());
        mlp.setMarginEnd(t.dp(b.kind() == WhatsNewDoc.Kind.BULLET ? 9 : 7));
        row.addView(markerView, mlp);

        ParagraphTextView tv = buildRichView(ctx, t, b.text(), b.spans(), t.bodySp, bodyLhPx,
            t.fg, t.readTypeface, onLink);
        row.addView(tv, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = t.dp(2);
        lp.bottomMargin = t.dp(7);
        parent.addView(row, lp);
    }

    private static void addQuote(
        Context ctx, NativeTheme t, LinearLayout parent, WhatsNewDoc.Block b, int bodyLhPx, Consumer<String> onLink
    ) {
        LinearLayout box = new LinearLayout(ctx);
        box.setOrientation(LinearLayout.HORIZONTAL);
        box.setPadding(t.dp(12), t.dp(9), t.dp(12), t.dp(9));
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(t.quoteBg);
        bg.setCornerRadius(UserBubbleHelper.quoteCornerPx(t));
        box.setBackground(bg);

        View bar = new View(ctx);
        bar.setBackground(UserBubbleHelper.applyQuoteBarBackground(new GradientDrawable(), t, t.quoteBar));
        LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(t.dp(3), ViewGroup.LayoutParams.MATCH_PARENT);
        blp.setMarginEnd(t.dp(10));
        box.addView(bar, blp);

        ParagraphTextView tv = buildRichView(ctx, t, b.text(), b.spans(), t.bodySp, bodyLhPx,
            t.fgSub, t.readTypeface, onLink);
        box.addView(tv, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = t.dp(6);
        lp.bottomMargin = t.dp(6);
        parent.addView(box, lp);
    }

    private static void addCodeBlock(Context ctx, NativeTheme t, LinearLayout parent, WhatsNewDoc.Block b) {
        HorizontalScrollView hsv = new HorizontalScrollView(ctx);
        hsv.setOverScrollMode(View.OVER_SCROLL_NEVER);
        hsv.setHorizontalScrollBarEnabled(false);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(t.codeBg);
        bg.setCornerRadius(t.dpF(t.tokens.rules.codeBlockCornerDp()));
        bg.setStroke(t.borderPx(t.tokens.rules.codeBlockStrokeDp()), t.tokens.rules.codeCardOutlineColor(t.tokens));
        hsv.setBackground(bg);

        TextView tv = new TextView(ctx);
        tv.setText(b.text());
        tv.setTextColor(t.fg);
        tv.setTypeface(t.monoTypeface);
        tv.setFontFeatureSettings(NativeFontLoader.MONO_FONT_FEATURE_SETTINGS);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, t.uiSp(12.5f));
        tv.setIncludeFontPadding(false);
        tv.setLineSpacing(t.dpF(3), 1f);
        tv.setPadding(t.dp(12), t.dp(10), t.dp(12), t.dp(10));
        hsv.addView(tv, new ViewGroup.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = t.dp(6);
        lp.bottomMargin = t.dp(8);
        parent.addView(hsv, lp);
    }

    private static ParagraphTextView buildRichView(
        Context ctx, NativeTheme t, String text, List<InlineSpan> spans,
        float cssSp, int lhPx, int color, Typeface tf, Consumer<String> onLink
    ) {
        ParagraphTextView tv = new ParagraphTextView(ctx);
        tv.applyTheme(t);
        tv.setIncludeFontPadding(false);
        tv.setTextColor(color);
        tv.setTypeface(tf, Typeface.NORMAL);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, t.readSp(cssSp));
        ParagraphBindHelper.applyCssLineBase(tv);
        tv.setLetterSpacing(NativeFontLoader.readLetterSpacing(t.useSerif));
        RichTextFormatter.Built built = RichTextFormatter.format(text, spans, t, lhPx, t.useSerif);
        RichTextFormatter.bindToView(tv, built, null, null, onLink);
        return tv;
    }
}
