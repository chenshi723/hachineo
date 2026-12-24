package ha.chi.neo.ui.widgets;

import android.content.Context;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.LinearLayout;

import ha.chi.neo.ui.theme.NativeTheme;

import java.util.List;

/**
 * 用户多图紧凑网格布局计算与行/缩略图控件池辅助（右对齐最多 5 列、89dp/68dp 方图、13dp 圆角、5dp 间距）。
 */
public final class UserImageGridHelper {
    public static final int MAX_COLS = 5;
    public static final int THUMB_DP = 68;
    public static final int GAP_DP = 5;
    public static final int CORNER_DP = 13;

    public record GridMetrics(int cols, int rows) {}

    private UserImageGridHelper() {}

    /** 纯 JVM 可测网格行列计算：每行最多 MAX_COLS(5) 列，窄容器自适应降列防裁切。 */
    public static GridMetrics computeGridMetrics(int imageCount, int availWidthPx, int thumbPx, int gapPx) {
        if (imageCount <= 0) return new GridMetrics(1, 0);
        int safeThumb = Math.max(1, thumbPx);
        int safeGap = Math.max(0, gapPx);
        int fitCols = availWidthPx > 0
            ? Math.max(1, (availWidthPx + safeGap) / (safeThumb + safeGap))
            : MAX_COLS;
        int cols = Math.min(MAX_COLS, fitCols);
        int rows = (imageCount + cols - 1) / cols;
        return new GridMetrics(cols, rows);
    }

    public static int resolveAvailWidthPx(View box, NativeTheme theme) {
        int containerW = UserBubbleHelper.resolveContainerWidthPx(box, theme);
        int usableW = Math.max(1, containerW - 2 * UserBubbleHelper.boxPadH(theme));
        int maxGridW = Math.min(theme.dp(680), Math.round(usableW * 0.85f));
        return Math.max(theme.dp(THUMB_DP), maxGridW);
    }

    public static void layoutTilesInRows(
        Context ctx,
        LinearLayout gridBox,
        List<LinearLayout> rowPool,
        List<ImageBlockView> tilePool,
        int imageCount,
        int cols,
        NativeTheme theme
    ) {
        layoutTilesInRows(ctx, gridBox, rowPool, tilePool, imageCount, cols, theme, true);
    }

    public static void layoutTilesInRows(
        Context ctx,
        LinearLayout gridBox,
        List<LinearLayout> rowPool,
        List<ImageBlockView> tilePool,
        int imageCount,
        int cols,
        NativeTheme theme,
        boolean compact
    ) {
        int thumbPx = Math.max(1, theme.dp(ImageBlockView.userThumbSizeDp(compact)));
        int gapPx = Math.max(0, theme.dp(GAP_DP));
        int rowCount = (imageCount + cols - 1) / cols;

        while (rowPool.size() < rowCount) {
            LinearLayout row = new LinearLayout(ctx);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.END);
            LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            row.setLayoutParams(rlp);
            gridBox.addView(row);
            rowPool.add(row);
        }

        for (int r = 0; r < rowPool.size(); r++) {
            rowPool.get(r).removeAllViews();
        }
        for (int r = 0; r < rowPool.size(); r++) {
            LinearLayout row = rowPool.get(r);
            if (r >= rowCount) {
                row.setVisibility(View.GONE);
                continue;
            }
            row.setVisibility(View.VISIBLE);
            LinearLayout.LayoutParams rlp = (LinearLayout.LayoutParams) row.getLayoutParams();
            int topM = r > 0 ? gapPx : 0;
            if (rlp.topMargin != topM) {
                rlp.topMargin = topM;
                row.setLayoutParams(rlp);
            }
            int start = r * cols;
            int end = Math.min(imageCount, start + cols);
            for (int idx = start; idx < end; idx++) {
                ImageBlockView tile = tilePool.get(idx);
                if (tile.getParent() instanceof ViewGroup oldParent) oldParent.removeView(tile);
                tile.setUserThumbOptions(true, compact);
                LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(thumbPx, thumbPx);
                int startM = (idx > start) ? gapPx : 0;
                tlp.setMarginStart(startM);
                row.addView(tile, tlp);
            }
        }
    }
}
