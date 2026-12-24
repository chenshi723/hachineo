package ha.chi.neo.ui.widgets;

import android.graphics.drawable.GradientDrawable;
import android.view.View;
import android.view.ViewGroup;
import android.widget.LinearLayout;

import ha.chi.neo.ui.model.ParagraphBlock;
import ha.chi.neo.ui.theme.NativeTheme;
import ha.chi.neo.ui.theme.SkinRules;

import java.util.List;

/**
 * 用户气泡宽度、边距、内边距、圆角与布局更新辅助类（抽离自 ParagraphBinder，零 ui/chat/* 依赖）。
 */
public final class UserBubbleHelper {
    private UserBubbleHelper() {}

    /** 纯 JVM 可测用户气泡最大宽（Web 同步：容器宽 85%，封顶 maxCapPx / 680dp）。 */
    public static int computeUserBubbleMaxWidthPx(int containerWidthPx, int maxCapPx) {
        return Math.max(1, Math.min(maxCapPx, Math.round(containerWidthPx * 0.85f)));
    }

    /** 纯 JVM 可测边距变更重排守卫：仅当已布局且已挂载的视图真正发生边距变化时才触发 requestLayout。 */
    public static boolean shouldRequestLayoutOnMarginChange(boolean changed, boolean isLaidOut, boolean isAttached) {
        return changed && isLaidOut && isAttached;
    }

    public static boolean isRtl(View v) {
        return v != null && v.getLayoutDirection() == View.LAYOUT_DIRECTION_RTL;
    }

    public static void applyBackground(
        UserBubbleDrawable drawable,
        NativeTheme theme,
        boolean joinPrev,
        boolean joinNext
    ) {
        applyBackground(drawable, theme, joinPrev, joinNext, false);
    }

    public static void applyBackground(
        UserBubbleDrawable drawable,
        NativeTheme theme,
        boolean joinPrev,
        boolean joinNext,
        boolean rtl
    ) {
        SkinRules rules = theme.tokens.rules;
        float strokeWidthPx = theme.tokens.borderBubbleDp > 0f ? theme.borderPx(theme.tokens.borderBubbleDp) : 0f;
        float cornerDp = Math.max(0f, theme.tokens.cornerBubbleDp);
        float cornerRadiusPx = cornerDp > 0f ? theme.dpF(cornerDp) : 0f;
        float tailCornerPx = theme.dpF(rules.userBubbleTailCornerDp(cornerDp));
        drawable.configure(
            theme.userBubble,
            theme.userBorder,
            strokeWidthPx,
            cornerRadiusPx,
            tailCornerPx,
            joinPrev,
            joinNext,
            rtl
        );
    }

    public static int userTextColor(NativeTheme theme) {
        return theme.tokens.rules.userBubbleTextColor(theme.tokens);
    }

    public static float textSizeSpForParagraph(NativeTheme theme, String variant, int level) {
        if ("quote".equals(variant)) {
            return theme.bodySp;
        }
        if ("heading".equals(variant)) {
            // 对齐 Web style.css:2651：h1 1.27em / h2 1.17em / h3 1.07em / h4 1.00em
            float em = switch (level) {
                case 1 -> 1.27f;
                case 2 -> 1.17f;
                case 3 -> 1.07f;
                default -> 1.00f;
            };
            return theme.bodySp * em;
        }
        return theme.bodySp;
    }

    public static int markerColor(NativeTheme theme, String variant, String marker, boolean checked) {
        boolean isOrdered = marker != null && !marker.isEmpty()
            && marker.charAt(0) >= '0' && marker.charAt(0) <= '9';
        return theme.tokens.rules.listMarkerColor(theme.tokens, variant, isOrdered, checked);
    }

    public static float quoteCornerPx(NativeTheme theme) {
        return theme.tokens.cornerCardDp <= 0f ? 0f : theme.dpF(8);
    }

    /** 纯 JVM 可测引用/提示竖条两端半圆半径（直角皮肤归零，圆角皮肤取条宽一半形成精准半圆胶囊头）。 */
    public static float computeQuoteBarCornerPx(float cornerCardDp, int barWidthPx) {
        if (cornerCardDp <= 0f || barWidthPx <= 0) return 0f;
        return barWidthPx * 0.5f;
    }

    public static float quoteBarCornerPx(NativeTheme theme) {
        return computeQuoteBarCornerPx(theme.tokens.cornerCardDp, theme.dp(3));
    }

    public static GradientDrawable applyQuoteBarBackground(GradientDrawable bg, NativeTheme theme, int color) {
        bg.setShape(GradientDrawable.RECTANGLE);
        bg.setColor(color);
        bg.setCornerRadius(quoteBarCornerPx(theme));
        return bg;
    }

    public static int resolveContainerWidthPx(View box, NativeTheme theme) {
        if (box.getParent() instanceof View pv && pv.getWidth() > 0) {
            return Math.max(1, pv.getWidth() - pv.getPaddingLeft() - pv.getPaddingRight());
        }
        return Math.min(box.getResources().getDisplayMetrics().widthPixels, theme.dp(860));
    }

    public static int computeMaxWidthPx(View box, NativeTheme theme) {
        return computeUserBubbleMaxWidthPx(resolveContainerWidthPx(box, theme), theme.dp(680));
    }

    public static int computeBubbleTextMaxWidthPx(View box, NativeTheme theme) {
        return Math.max(1, computeMaxWidthPx(box, theme) - innerPadH(theme) - innerPadRight(theme));
    }

    /** 纯 JVM 可测用户气泡簇选区切片（按 fallbackPlainText '\n' 拼接偏移映射至子段落正文区间）。 */
    public static int[] sliceClusterSelection(List<ParagraphBlock> items, int index, int selStart, int selEnd) {
        if (items == null || index < 0 || index >= items.size() || selStart < 0 || selEnd <= selStart) {
            return new int[] { -1, -1 };
        }
        int offset = 0;
        for (int i = 0; i < index; i++) {
            if (i > 0) offset += 1;
            offset += items.get(i).fallbackPlainText().length();
        }
        if (index > 0) offset += 1;
        ParagraphBlock item = items.get(index);
        int markerPrefix = item.marker().isEmpty() ? 0 : (item.marker().length() + 1);
        int textStart = offset + markerPrefix;
        int textLen = item.text().length();
        int s = Math.max(0, selStart - textStart);
        int e = Math.min(textLen, selEnd - textStart);
        if (e <= s) return new int[] { -1, -1 };
        return new int[] { s, e };
    }

    public static int boxPadH(NativeTheme theme) {
        return theme.dp(12);
    }

    public static int innerPadH(NativeTheme theme) {
        return theme.dp(14);
    }

    public static int innerPadRight(NativeTheme theme) {
        return theme.dp(14);
    }

    public static int innerPadTop(NativeTheme theme, boolean joinPrev) {
        return !joinPrev ? theme.dp(9) : theme.dp(3);
    }

    public static int innerPadBottom(NativeTheme theme, boolean joinNext) {
        return !joinNext ? theme.dp(9) : theme.dp(3);
    }

    public static int marginTop(NativeTheme theme, boolean joinPrev) {
        return !joinPrev ? theme.dp(3) : 0;
    }

    public static int marginBottom(NativeTheme theme, boolean joinNext) {
        return !joinNext ? theme.dp(4) : 0;
    }

    public static void updateBubbleModeLayoutParams(LinearLayout bubble, View tv, boolean nextUserBubble) {
        LinearLayout.LayoutParams blp = (LinearLayout.LayoutParams) bubble.getLayoutParams();
        ViewGroup.LayoutParams tlp = tv.getLayoutParams();
        if (nextUserBubble) {
            blp.width = LinearLayout.LayoutParams.WRAP_CONTENT;
            blp.weight = 0f;
            tlp.width = ViewGroup.LayoutParams.WRAP_CONTENT;
        } else {
            blp.width = 0;
            blp.weight = 1f;
            tlp.width = ViewGroup.LayoutParams.MATCH_PARENT;
        }
        blp.height = LinearLayout.LayoutParams.WRAP_CONTENT;
        tlp.height = ViewGroup.LayoutParams.WRAP_CONTENT;
        bubble.setLayoutParams(blp);
        tv.setLayoutParams(tlp);
    }
}
