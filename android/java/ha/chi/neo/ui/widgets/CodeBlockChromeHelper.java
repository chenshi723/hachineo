package ha.chi.neo.ui.widgets;

import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.os.LocaleList;
import android.text.Spannable;
import android.text.SpannableStringBuilder;
import android.text.Spanned;
import android.text.SpannedString;
import android.text.TextPaint;
import android.text.style.ForegroundColorSpan;
import android.text.style.MetricAffectingSpan;
import android.text.style.ParagraphStyle;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.TextView;

import ha.chi.neo.ui.model.CodeBlock;
import ha.chi.neo.ui.model.CodeToken;
import ha.chi.neo.ui.theme.NativeFontLoader;
import ha.chi.neo.ui.theme.NativeTheme;
import ha.chi.neo.ui.theme.SkinRules;

import java.util.List;

/**
 * CodeBlockView 行为等价的外观样式、剪贴板复制与虚线分隔条辅助类（纯提取，不改变任何渲染与测量语义）。
 */
final class CodeBlockChromeHelper {
    private CodeBlockChromeHelper() {}

    static boolean isTypographyChanged(NativeTheme prev, NativeTheme theme) {
        return prev == null || prev.monoTypeface != theme.monoTypeface
            || Float.compare(prev.bodySp, theme.bodySp) != 0
            || Float.compare(prev.fontScale, theme.fontScale) != 0
            || Float.compare(prev.density, theme.density) != 0;
    }

    static boolean isHighlightPaletteChanged(NativeTheme prev, NativeTheme theme) {
        return prev == null || prev.fg != theme.fg
            || prev.hlKeyword != theme.hlKeyword || prev.hlString != theme.hlString
            || prev.hlComment != theme.hlComment || prev.hlNumber != theme.hlNumber || prev.hlType != theme.hlType
            || prev.hlTitle != theme.hlTitle || prev.hlAttr != theme.hlAttr || prev.hlMeta != theme.hlMeta
            || prev.hlAdd != theme.hlAdd || prev.hlDel != theme.hlDel;
    }

    static void applyCardChrome(
        CodeBlockView host, NativeTheme theme, boolean typoChanged,
        GradientDrawable cardBg, GradientDrawable headBg, float[] headRadii,
        DashedDividerView headerDivider, TextView langText, TextView metaText,
        TextView expandBtn, GradientDrawable expandBtnBg, TextView codeView
    ) {
        SkinRules rules = theme.tokens.rules;
        float r = theme.dpF(rules.codeBlockCornerDp());
        int strokeW = theme.borderPx(1f);
        int strokeColor = rules.codeCardOutlineColor(theme.tokens);

        if (host.getPaddingLeft() != strokeW || host.getPaddingTop() != strokeW) {
            host.setPadding(strokeW, strokeW, strokeW, strokeW);
        }
        cardBg.setColor(theme.codeBg);
        cardBg.setCornerRadius(r);
        cardBg.setStroke(strokeW, strokeColor);

        headBg.setColor(theme.codeHeaderBg);
        float innerR = Math.max(0f, r - strokeW);
        headRadii[0] = headRadii[1] = headRadii[2] = headRadii[3] = innerR;
        headRadii[4] = headRadii[5] = headRadii[6] = headRadii[7] = 0f;
        headBg.setCornerRadii(headRadii);
        headerDivider.configure(strokeColor, theme.dpF(3f), theme.dpF(3f));

        langText.setTextColor(theme.tokens.fg3Decor);
        metaText.setTextColor(theme.fgMuted);
        styleBtn(expandBtn, expandBtnBg, theme, 16f, true);
        if (typoChanged) {
            langText.setTypeface(theme.monoTypeface, Typeface.NORMAL);
            langText.setTextSize(TypedValue.COMPLEX_UNIT_SP, theme.uiSp(11f));
            metaText.setTypeface(theme.uiTypeface);
            metaText.setTextSize(TypedValue.COMPLEX_UNIT_SP, theme.uiSp(10.5f));
            expandBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, theme.uiSp(12f));
            codeView.setTypeface(theme.monoTypeface);
            codeView.setTextSize(TypedValue.COMPLEX_UNIT_SP, theme.uiSp(theme.bodySp * 0.862f));
            codeView.setFontFeatureSettings(NativeFontLoader.MONO_FONT_FEATURE_SETTINGS);
            codeView.setLineSpacing(0f, 1.6f);
        }
    }

    static void styleBtn(TextView b, GradientDrawable bg, NativeTheme t, float radiusDp, boolean accentText) {
        b.setTextColor(accentText ? t.accent : t.fgSub);
        b.setTypeface(t.uiBoldTypeface);
        bg.setColor(t.tokens.bg3);
        bg.setCornerRadius(t.dpF(radiusDp));
        bg.setStroke(0, 0);
    }

    static void updateLayoutChrome(
        NativeTheme theme, boolean hasLangHeader, TextView copyBtn, CodeGutterView gutterView, TextView codeView
    ) {
        if (theme == null) return;
        if (copyBtn.getLayoutParams() instanceof FrameLayout.LayoutParams clp) {
            int topM = theme.dp(hasLangHeader ? 3 : 6);
            int endM = theme.dp(6);
            if (clp.topMargin != topM || clp.getMarginEnd() != endM) {
                clp.topMargin = topM;
                clp.setMarginEnd(endM);
                copyBtn.setLayoutParams(clp);
            }
        }
        boolean showGutter = gutterView.getVisibility() == View.VISIBLE;
        int padL = theme.dp(showGutter ? 10 : 12);
        int padR = theme.dp(hasLangHeader ? 12 : 56);
        int padV = theme.dp(10);
        if (codeView.getPaddingLeft() != padL || codeView.getPaddingTop() != padV
            || codeView.getPaddingRight() != padR || codeView.getPaddingBottom() != padV) {
            codeView.setPadding(padL, padV, padR, padV);
        }
    }

    static boolean copyCodeToClipboard(Context ctx, CodeBlock block, Runnable onCopy) {
        try {
            ClipboardManager cm = (ClipboardManager) ctx.getSystemService(Context.CLIPBOARD_SERVICE);
            if (onCopy != null) {
                if (cm == null) return false;
                onCopy.run();
                return true;
            }
            if (cm == null || block == null || block.code().isEmpty()) return false;
            String tag = block.lang().isEmpty() ? NativeTheme.t("代码") : block.lang();
            cm.setPrimaryClip(ClipData.newPlainText(tag, block.code()));
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    static void updateExpandButton(TextView expandBtn, CodeBlockSlicer.DisplaySlice slice, boolean codeExpanded) {
        if (slice.collapsible()) {
            String btnText = (!codeExpanded && slice.truncated())
                ? (NativeTheme.t("查看") + " " + NativeTheme.t("全部") + " (" + slice.totalLines() + ")")
                : NativeTheme.t("收起");
            expandBtn.setText(btnText);
            if (expandBtn.getVisibility() != View.VISIBLE) expandBtn.setVisibility(View.VISIBLE);
        } else if (expandBtn.getVisibility() != View.GONE) {
            expandBtn.setVisibility(View.GONE);
        }
    }

    static String highlightCacheKey(String blockId, String code, List<CodeToken> tokens, NativeTheme theme) {
        return blockId + ":" + code.length() + ":" + code.hashCode() + ":" + tokens.size()
            + ":" + theme.fg + ":" + theme.hlKeyword + ":" + theme.hlString
            + ":" + theme.hlComment + ":" + theme.hlNumber + ":" + theme.hlType + ":" + theme.hlTitle
            + ":" + theme.hlAttr + ":" + theme.hlMeta + ":" + theme.hlAdd + ":" + theme.hlDel;
    }

    static CharSequence buildHighlightSpans(String code, List<CodeToken> tokens, NativeTheme theme) {
        SpannableStringBuilder sb = new SpannableStringBuilder(code);
        int len = code.length();
        for (CodeToken tok : tokens) {
            int s = Math.max(0, Math.min(len, tok.start()));
            int e = Math.max(s, Math.min(len, tok.end()));
            if (e <= s) continue;
            int color = theme.colorForToken(tok.cls());
            if (color != theme.fg) sb.setSpan(new ForegroundColorSpan(color), s, e, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE);
        }
        return new SpannedString(sb);
    }

    static void styleInitialTextViews(NativeTheme theme, TextView metaText, TextView codeView, TextView expandBtn, GradientDrawable expandBtnBg) {
        metaText.setTextSize(TypedValue.COMPLEX_UNIT_SP, theme.uiSp(10.5f));
        metaText.setTypeface(theme.uiTypeface);
        metaText.setIncludeFontPadding(false);
        metaText.setPadding(theme.dp(8), 0, 0, 0);
        metaText.setVisibility(View.GONE);
        codeView.setTypeface(theme.monoTypeface);
        codeView.setTextSize(TypedValue.COMPLEX_UNIT_SP, theme.uiSp(theme.bodySp * 0.862f));
        codeView.setFontFeatureSettings(NativeFontLoader.MONO_FONT_FEATURE_SETTINGS);
        codeView.setLineSpacing(0f, 1.6f);
        codeView.setIncludeFontPadding(false);
        codeView.setHorizontallyScrolling(true);
        expandBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, theme.uiSp(12f));
        expandBtn.setTypeface(theme.uiBoldTypeface);
        expandBtn.setGravity(Gravity.CENTER);
        expandBtn.setPadding(theme.dp(14), theme.dp(6), theme.dp(14), theme.dp(6));
        expandBtn.setBackground(expandBtnBg);
        expandBtn.setStateListAnimator(null);
        expandBtn.setClickable(true);
        expandBtn.setFocusable(true);
        expandBtn.setVisibility(View.GONE);
    }

    /**
     * 保守校验当前 CodeTextView 文本与配置是否满足宽度缓存条件；
     * 任何未知度量 span、段落样式 span、文本变换、ellipsize、compound drawable 或非 UNSPECIFIED/WRAP_CONTENT/横滚态均返回 null 走原路径。
     */
    static CodeWidthCache.Key buildWidthCacheKey(
        TextView tv, CharSequence trustedHlRef, String trustedDisplayText,
        int wSpec, int suggestedMinW, boolean horizScrolling, boolean hasCompoundDrawables,
        LocaleList[] localeRefCache, String[] localeTagCache
    ) {
        if (!horizScrolling || View.MeasureSpec.getMode(wSpec) != View.MeasureSpec.UNSPECIFIED) return null;
        ViewGroup.LayoutParams lp = tv.getLayoutParams();
        if (lp == null || lp.width != ViewGroup.LayoutParams.WRAP_CONTENT) return null;
        if (hasCompoundDrawables) return null;
        int padL = tv.getCompoundPaddingLeft();
        int padR = tv.getCompoundPaddingRight();
        int padT = tv.getCompoundPaddingTop();
        int padB = tv.getCompoundPaddingBottom();
        if (padL != tv.getPaddingLeft() || padR != tv.getPaddingRight()
            || padT != tv.getPaddingTop() || padB != tv.getPaddingBottom()) return null;
        if (tv.getTransformationMethod() != null || tv.getEllipsize() != null) return null;
        if (tv.getMaxLines() != Integer.MAX_VALUE || tv.getMinLines() > 0) return null;
        CharSequence hint = tv.getHint();
        if (hint != null && hint.length() > 0) return null;

        String safeText = extractSafeDisplayText(tv.getText(), trustedHlRef, trustedDisplayText);
        if (safeText == null) return null;

        TextPaint p = tv.getPaint();
        if (p == null) return null;
        float textSize = p.getTextSize();
        float scaleX = p.getTextScaleX();
        float letterSp = p.getLetterSpacing();
        float skewX = p.getTextSkewX();
        float density = p.density;
        float lsAdd = tv.getLineSpacingExtra();
        float lsMult = tv.getLineSpacingMultiplier();
        if (!Float.isFinite(textSize) || textSize <= 0f || !Float.isFinite(scaleX) || scaleX <= 0f
            || !Float.isFinite(letterSp) || !Float.isFinite(skewX) || !Float.isFinite(density) || density <= 0f
            || !Float.isFinite(lsAdd) || !Float.isFinite(lsMult)) {
            return null;
        }

        Typeface tf = p.getTypeface();
        int tfStyle = tf != null ? tf.getStyle() : 0;
        String fontFeat = p.getFontFeatureSettings();
        String fontVar = Build.VERSION.SDK_INT >= 26 ? p.getFontVariationSettings() : null;
        String locales = resolveLocaleTags(tv, localeRefCache, localeTagCache);
        int breakStrat = Build.VERSION.SDK_INT >= 23 ? tv.getBreakStrategy() : 0;
        int hyphenFreq = Build.VERSION.SDK_INT >= 23 ? tv.getHyphenationFrequency() : 0;
        int justMode = Build.VERSION.SDK_INT >= 26 ? tv.getJustificationMode() : 0;
        boolean fallbackLs = Build.VERSION.SDK_INT >= 28 && tv.isFallbackLineSpacing();
        int lbStyle = Build.VERSION.SDK_INT >= 33 ? tv.getLineBreakStyle() : 0;
        int lbWordStyle = Build.VERSION.SDK_INT >= 33 ? tv.getLineBreakWordStyle() : 0;

        int styleFlags = (tv.getIncludeFontPadding() ? 1 : 0)
            | (p.isElegantTextHeight() ? 2 : 0)
            | (fallbackLs ? 4 : 0)
            | ((tv.getLayoutDirection() & 0x3) << 3)
            | ((tv.getTextDirection() & 0xF) << 5)
            | ((justMode & 0x7) << 9)
            | ((lbStyle & 0xF) << 12)
            | ((lbWordStyle & 0xF) << 16)
            | ((tv.getGravity() & 0xFFF) << 20);

        return new CodeWidthCache.Key(
            safeText, tf, tfStyle,
            Float.floatToIntBits(textSize), Float.floatToIntBits(scaleX),
            Float.floatToIntBits(letterSp), Float.floatToIntBits(skewX),
            p.getFlags(), Float.floatToIntBits(density),
            fontFeat, fontVar, locales, styleFlags, breakStrat, hyphenFreq,
            Float.floatToIntBits(lsAdd), Float.floatToIntBits(lsMult),
            padL, padR, padT, padB,
            tv.getMinWidth(), tv.getMaxWidth(), suggestedMinW, tv.getMinEms(), tv.getMaxEms()
        );
    }

    private static String extractSafeDisplayText(CharSequence cur, CharSequence trustedHlRef, String trustedDisplayText) {
        if (cur == null) return null;
        int len = cur.length();
        if (len <= 0 || len > CodeWidthCache.MAX_ENTRY_CHARS) return null;
        // 快速零分配路径：本类 buildHighlightSpans 产出的 SpannedString 仅含 ForegroundColorSpan（非度量 span）
        if (cur == trustedHlRef && trustedDisplayText != null && trustedDisplayText.length() == len) {
            return trustedDisplayText;
        }
        if (cur instanceof String s) return s;
        if (cur instanceof Spanned sp) {
            if (sp.getSpans(0, len, MetricAffectingSpan.class).length > 0) return null;
            if (sp.getSpans(0, len, ParagraphStyle.class).length > 0) return null;
            return cur.toString();
        }
        return null;
    }

    private static String resolveLocaleTags(TextView tv, LocaleList[] refCache, String[] tagCache) {
        if (Build.VERSION.SDK_INT >= 24) {
            LocaleList ll = tv.getTextLocales();
            if (ll == null) return "";
            if (refCache != null && tagCache != null && ll == refCache[0] && tagCache[0] != null) {
                return tagCache[0];
            }
            String tags = ll.toLanguageTags();
            if (refCache != null && tagCache != null) {
                refCache[0] = ll;
                tagCache[0] = tags;
            }
            return tags;
        }
        return tv.getTextLocale() != null ? tv.getTextLocale().toLanguageTag() : "";
    }

    /** 硬件加速自绘虚线分隔条（零 LAYER_TYPE_SOFTWARE 离屏位图）。 */
    static final class DashedDividerView extends View {
        private final Paint paint = new Paint();
        private float dashPx = 6f, gapPx = 6f;

        DashedDividerView(Context ctx) {
            super(ctx);
            paint.setStyle(Paint.Style.FILL);
        }

        void configure(int color, float dashPx, float gapPx) {
            float nd = Math.max(1f, dashPx), ng = Math.max(1f, gapPx);
            if (paint.getColor() == color && Float.compare(this.dashPx, nd) == 0 && Float.compare(this.gapPx, ng) == 0) return;
            paint.setColor(color);
            this.dashPx = nd;
            this.gapPx = ng;
            invalidate();
        }

        @Override protected void onDraw(Canvas c) {
            int w = getWidth(), h = getHeight();
            if (w <= 0 || h <= 0) return;
            float step = dashPx + gapPx, top = Math.max(0f, h * 0.5f - 0.5f), bot = Math.min(h, top + Math.max(1f, h * 0.65f));
            for (float x = 0f; x < w; x += step) c.drawRect(x, top, Math.min(w, x + dashPx), bot, paint);
        }
    }
}
