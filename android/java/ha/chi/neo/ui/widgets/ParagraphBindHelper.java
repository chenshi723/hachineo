package ha.chi.neo.ui.widgets;

import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.TextView;

import ha.chi.neo.ui.model.InlineSpan;
import ha.chi.neo.ui.theme.NativeFontLoader;
import ha.chi.neo.ui.theme.NativeTheme;

import java.util.List;
import java.util.function.Consumer;

/**
 * ParagraphBinder 气泡装饰、列表标号、富文本选区与长按接线辅助类（零 ui/chat/* 依赖）。
 */
public final class ParagraphBindHelper {
    public static final class MarkerState {
        public NativeTheme theme;
        public boolean visible;
        public boolean styled;
        public String lastText = "";
        public int lastColor;
        public int lastIndent = -1;
        public boolean lastDotMode;
        public final GradientDrawable bulletDot = new GradientDrawable();
    }

    private ParagraphBindHelper() {}

    public static void attachLongPress(
        LinearLayout box, LinearLayout bubble, ParagraphTextView tv, Runnable onLongPress
    ) {
        attachLongPress(box, bubble, tv, onLongPress == null ? null : (Consumer<View>) v -> onLongPress.run());
    }

    public static void attachLongPress(
        LinearLayout box, LinearLayout bubble, ParagraphTextView tv, Consumer<View> onLongPress
    ) {
        View.OnLongClickListener longPress = v -> {
            if (onLongPress != null) onLongPress.accept(v);
            return true;
        };
        box.setOnLongClickListener(longPress);
        bubble.setOnLongClickListener(longPress);
        tv.setOnLongClickListener(longPress);
    }

    public static void applyBubbleChrome(
        LinearLayout box,
        LinearLayout bubble,
        ParagraphTextView tv,
        GradientDrawable quoteBg,
        UserBubbleDrawable userBg,
        boolean nextUserBubble,
        int nextBgMode,
        boolean isUser,
        String variant,
        boolean joinPrev,
        boolean joinNext,
        boolean rtl,
        NativeTheme theme
    ) {
        boolean quoteCard = "quote".equals(variant) && theme.tokens.rules.blockquoteHasCard();
        if (quoteCard) {
            quoteBg.setColor(theme.quoteBg);
            quoteBg.setCornerRadius(UserBubbleHelper.quoteCornerPx(theme));
        } else if (isUser) {
            UserBubbleHelper.applyBackground(userBg, theme, joinPrev, joinNext, rtl);
        }
        box.setBackground(nextBgMode == 1 && quoteCard ? quoteBg : null);
        bubble.setBackground(nextUserBubble ? userBg : null);
        tv.setInUserBubble(nextUserBubble);
        if (nextUserBubble) bubble.invalidate();
    }

    /** 统一关闭回退字体行距膨胀并重置倍数为 1x，由 FixedLineHeightSpan 精确锁定 Web CSS 行盒高度。 */
    public static void applyCssLineBase(TextView tv) {
        if (tv == null) return;
        if (Build.VERSION.SDK_INT >= 28) tv.setFallbackLineSpacing(false);
        tv.setLineSpacing(0f, 1f);
    }

    /** 列表项左缩进（对齐 Web ul/ol 每层 padding-inline-start: 21px：一级文字起于 +21dp，二级起于 +42dp）。 */
    public static int listExtraLeftDp(int indent, String marker) {
        int lv = Math.max(0, indent);
        if ("•".equals(marker)) return lv * 21 + 9;
        int ordBase = (marker != null && marker.length() >= 3) ? 0 : 5;
        return lv * 21 + ordBase;
    }

    public static int listItemPadTop(NativeTheme theme) {
        return theme.dp(1.5f);
    }

    public static int listItemPadBottom(NativeTheme theme) {
        return theme.dp(1.5f);
    }

    public static int blockquotePadV(NativeTheme theme) {
        return theme.tokens.rules.blockquoteHasCard() ? theme.dp(8) : theme.dp(2);
    }

    public static void bindMarker(
        TextView markerView,
        MarkerState state,
        NativeTheme theme,
        String variant,
        boolean isUser,
        String marker,
        boolean checked
    ) {
        bindMarker(markerView, state, theme, variant, isUser, marker, checked, 0);
    }

    public static void bindMarker(
        TextView markerView,
        MarkerState state,
        NativeTheme theme,
        String variant,
        boolean isUser,
        String marker,
        boolean checked,
        int indent
    ) {
        boolean showMarker = !"quote".equals(variant) && !isUser && !"heading".equals(variant) && !marker.isEmpty();
        if (showMarker) {
            if (!state.visible) {
                state.visible = true;
                markerView.setVisibility(View.VISIBLE);
            }
            boolean dotMode = "•".equals(marker);
            int lv = Math.max(0, indent);
            int mColor = UserBubbleHelper.markerColor(theme, variant, marker, checked);
            if (!state.styled || state.theme != theme || state.lastDotMode != dotMode) {
                markerView.setIncludeFontPadding(false);
                markerView.setGravity(Gravity.CENTER_VERTICAL);
                markerView.setTextSize(TypedValue.COMPLEX_UNIT_SP, theme.readSp(theme.bodySp));
                markerView.setTypeface(theme.readTypeface, Typeface.NORMAL);
                applyCssLineBase(markerView);
                int lhPx = RichTextFormatter.computeLineHeightPx(
                    theme, theme.bodySp, RichTextFormatter.cssLineHeightRatio(theme.useSerif));
                markerView.setMinimumHeight(lhPx);
                markerView.setLetterSpacing(NativeFontLoader.readLetterSpacing(theme.useSerif));
                if (markerView.getLayoutParams() instanceof LinearLayout.LayoutParams mlp) {
                    int me = theme.dp(dotMode ? 7 : 5);
                    if (mlp.getMarginEnd() != me) {
                        mlp.setMarginEnd(me);
                        markerView.setLayoutParams(mlp);
                    }
                }
                state.styled = true;
                state.theme = theme;
                state.lastDotMode = dotMode;
                state.lastColor = 0;
                state.lastIndent = -1;
                state.lastText = "\uFFFF";
            }
            if (dotMode) {
                if (state.lastColor != mColor || state.lastIndent != lv || !"\u200B".equals(state.lastText)) {
                    state.lastColor = mColor;
                    state.lastIndent = lv;
                    state.lastText = "\u200B";
                    if (lv == 1) {
                        int d = Math.max(5, theme.dp(5.5f));
                        int sw = Math.max(1, Math.round(theme.dpF(1.25f)));
                        state.bulletDot.setShape(GradientDrawable.OVAL);
                        state.bulletDot.setColor(0);
                        state.bulletDot.setStroke(sw, mColor);
                        state.bulletDot.setBounds(0, 0, d, d);
                    } else if (lv >= 2) {
                        int d = Math.max(4, theme.dp(4.5f));
                        state.bulletDot.setShape(GradientDrawable.RECTANGLE);
                        state.bulletDot.setColor(mColor);
                        state.bulletDot.setStroke(0, 0);
                        state.bulletDot.setBounds(0, 0, d, d);
                    } else {
                        int d = Math.max(4, theme.dp(5f));
                        state.bulletDot.setShape(GradientDrawable.OVAL);
                        state.bulletDot.setColor(mColor);
                        state.bulletDot.setStroke(0, 0);
                        state.bulletDot.setBounds(0, 0, d, d);
                    }
                    markerView.setText("\u200B");
                    markerView.setCompoundDrawablesRelative(state.bulletDot, null, null, null);
                }
            } else {
                if (markerView.getCompoundDrawablesRelative()[0] != null) {
                    markerView.setCompoundDrawablesRelative(null, null, null, null);
                }
                if (!marker.equals(state.lastText)) {
                    state.lastText = marker;
                    markerView.setText(marker);
                }
                if (state.lastColor != mColor) {
                    state.lastColor = mColor;
                    markerView.setTextColor(mColor);
                }
            }
        } else if (state.visible) {
            state.visible = false;
            markerView.setVisibility(View.GONE);
        }
    }

    public static void bindUserClusterMarker(
        TextView markerView,
        MarkerState state,
        NativeTheme theme,
        String variant,
        String marker
    ) {
        boolean showMarker = ("list".equals(variant) || "task".equals(variant)) && marker != null && !marker.isEmpty();
        if (showMarker) {
            if (!state.visible) {
                state.visible = true;
                markerView.setVisibility(View.VISIBLE);
            }
            if (!state.styled || state.theme != theme) {
                markerView.setTextSize(TypedValue.COMPLEX_UNIT_SP, theme.bodySp * NativeFontLoader.uiFontSizeAdjust());
                markerView.setTypeface(theme.uiTypeface, Typeface.NORMAL);
                applyCssLineBase(markerView);
                int lhPx = RichTextFormatter.computeLineHeightPx(
                    theme, theme.bodySp, RichTextFormatter.cssLineHeightRatio(false));
                markerView.setMinimumHeight(lhPx);
                markerView.setLetterSpacing(0f);
                state.styled = true;
                state.theme = theme;
            }
            if (!marker.equals(state.lastText)) {
                state.lastText = marker;
                markerView.setText(marker);
            }
            int mColor = UserBubbleHelper.userTextColor(theme);
            if (state.lastColor != mColor) {
                state.lastColor = mColor;
                markerView.setTextColor(mColor);
            }
        } else if (state.visible) {
            state.visible = false;
            markerView.setVisibility(View.GONE);
        }
    }

    public static void bindRichTextAndSelection(
        ParagraphTextView tv,
        String text,
        List<InlineSpan> spans,
        NativeTheme theme,
        Object cachedMetricsParams,
        Runnable onRenderCrash,
        int selStart,
        int selEnd,
        Consumer<String> linkHandler
    ) {
        bindRichTextAndSelection(tv, text, spans, theme, cachedMetricsParams, onRenderCrash,
            selStart, selEnd, linkHandler, -1, theme != null && theme.useSerif);
    }

    public static void bindRichTextAndSelection(
        ParagraphTextView tv,
        String text,
        List<InlineSpan> spans,
        NativeTheme theme,
        Object cachedMetricsParams,
        Runnable onRenderCrash,
        int selStart,
        int selEnd,
        Consumer<String> linkHandler,
        int lineHeightPx,
        boolean useSerif
    ) {
        int lhPx = lineHeightPx >= 0 ? lineHeightPx : (theme != null
            ? RichTextFormatter.computeLineHeightPx(theme, theme.bodySp, RichTextFormatter.cssLineHeightRatio(useSerif))
            : 0);
        RichTextFormatter.Built built = RichTextFormatter.format(text, spans, theme, lhPx, useSerif);
        tv.beginBindBatch();
        try {
            RichTextFormatter.bindToView(tv, built, cachedMetricsParams, onRenderCrash, linkHandler);
            tv.setSelectionRange(selStart, selEnd);
        } finally {
            tv.endBindBatch();
        }
    }

    /** 流式逐帧揭示快路径：跳过富文本/预计算/几何三层 LRU 写入，防止瞬态前缀冲刷历史块缓存。 */
    public static void bindRichTextAndSelectionStreaming(
        ParagraphTextView tv,
        String text,
        List<InlineSpan> spans,
        NativeTheme theme,
        int selStart,
        int selEnd,
        Consumer<String> linkHandler,
        int lineHeightPx,
        boolean useSerif
    ) {
        int lhPx = lineHeightPx >= 0 ? lineHeightPx : (theme != null
            ? RichTextFormatter.computeLineHeightPx(theme, theme.bodySp, RichTextFormatter.cssLineHeightRatio(useSerif))
            : 0);
        RichTextFormatter.Built built = RichTextFormatter.format(text, spans, theme, lhPx, useSerif, false);
        tv.beginBindBatch();
        try {
            RichTextFormatter.bindToViewStreaming(tv, built, linkHandler);
            tv.setSelectionRange(selStart, selEnd);
        } finally {
            tv.endBindBatch();
        }
    }

    public static void applyPadding(View v, int[] lastPad, int l, int t, int r, int b) {
        if (lastPad[0] != l || lastPad[1] != t || lastPad[2] != r || lastPad[3] != b) {
            lastPad[0] = l; lastPad[1] = t; lastPad[2] = r; lastPad[3] = b;
            v.setPadding(l, t, r, b);
        }
    }

    public static void applyMargins(View v, int[] lastMargins, int l, int t, int r, int b) {
        if (lastMargins[0] == l && lastMargins[1] == t && lastMargins[2] == r && lastMargins[3] == b) {
            return;
        }
        ViewGroup.LayoutParams lp = v.getLayoutParams();
        if (lp instanceof ViewGroup.MarginLayoutParams mlp) {
            lastMargins[0] = l; lastMargins[1] = t; lastMargins[2] = r; lastMargins[3] = b;
            if (mlp.leftMargin != l || mlp.topMargin != t || mlp.rightMargin != r || mlp.bottomMargin != b) {
                mlp.setMargins(l, t, r, b);
                if (UserBubbleHelper.shouldRequestLayoutOnMarginChange(true, v.isLaidOut(), v.isAttachedToWindow())) {
                    v.requestLayout();
                }
            }
        }
    }
}
