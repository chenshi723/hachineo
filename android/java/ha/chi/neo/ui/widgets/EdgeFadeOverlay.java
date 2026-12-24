package ha.chi.neo.ui.widgets;

import android.content.Context;
import android.graphics.drawable.GradientDrawable;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;

import androidx.annotation.NonNull;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;

import ha.chi.neo.ui.theme.NativeTheme;

/**
 * 聊天列表顶底 18dp 柔和渐隐遮罩（零 GC 复用 GradientDrawable.setColors，仅在可滚方向出现时展示）。
 */
public final class EdgeFadeOverlay {
    public static final int FADE_HEIGHT_DP = 18;

    private final View topView;
    private final View bottomView;
    private final GradientDrawable topDrawable;
    private final GradientDrawable bottomDrawable;
    private final int[] gradientColors = new int[2];
    private boolean hasBg;
    private int lastBg;

    private EdgeFadeOverlay(Context ctx, NativeTheme theme) {
        topDrawable = new GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM, new int[] { 0, 0 });
        bottomDrawable = new GradientDrawable(GradientDrawable.Orientation.BOTTOM_TOP, new int[] { 0, 0 });

        topView = new View(ctx);
        topView.setClickable(false);
        topView.setFocusable(false);
        topView.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        topView.setBackground(topDrawable);
        topView.setVisibility(View.INVISIBLE);

        bottomView = new View(ctx);
        bottomView.setClickable(false);
        bottomView.setFocusable(false);
        bottomView.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        bottomView.setBackground(bottomDrawable);
        bottomView.setVisibility(View.INVISIBLE);

        applyTheme(theme);
    }

    /** 纯 JVM 可测透明边缘色计算（保留 RGB、将 Alpha 归零）。 */
    public static int transparentEdgeColor(int opaqueColor) {
        return opaqueColor & 0x00FFFFFF;
    }

    public static EdgeFadeOverlay attach(FrameLayout host, NativeTheme theme) {
        EdgeFadeOverlay overlay = new EdgeFadeOverlay(host.getContext(), theme);
        int h = theme != null ? theme.dp(FADE_HEIGHT_DP) : 18;
        host.addView(overlay.topView, new FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, h, Gravity.TOP));
        host.addView(overlay.bottomView, new FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, h, Gravity.BOTTOM));
        return overlay;
    }

    public static EdgeFadeOverlay installOn(FrameLayout host, View scrollable, NativeTheme theme) {
        EdgeFadeOverlay overlay = attach(host, theme);
        if (scrollable instanceof RecyclerView rv) {
            rv.addOnScrollListener(new RecyclerView.OnScrollListener() {
                @Override
                public void onScrolled(@NonNull RecyclerView recyclerView, int dx, int dy) {
                    overlay.syncFor(recyclerView);
                }
            });
        } else if (scrollable != null) {
            scrollable.setOnScrollChangeListener((v, sx, sy, osx, osy) -> overlay.syncFor(v));
        }
        if (scrollable != null) {
            scrollable.addOnLayoutChangeListener((v, l, t, r, b, ol, ot, or, ob) -> overlay.syncFor(v));
            overlay.syncFor(scrollable);
        }
        return overlay;
    }

    public void applyTheme(NativeTheme theme) {
        if (theme == null) return;
        int bg = theme.bg;
        if (hasBg && bg == lastBg) return;
        hasBg = true;
        lastBg = bg;
        gradientColors[0] = bg;
        gradientColors[1] = transparentEdgeColor(bg);
        topDrawable.setColors(gradientColors);
        bottomDrawable.setColors(gradientColors);
        topView.invalidate();
        bottomView.invalidate();
    }

    public void syncFor(View scrollable) {
        if (scrollable == null) {
            updateVisibility(false, false);
            return;
        }
        if (scrollable instanceof RecyclerView rv && rv.getLayoutManager() instanceof LinearLayoutManager lm) {
            int childCount = rv.getChildCount();
            RecyclerView.Adapter<?> ad = rv.getAdapter();
            int itemCount = ad == null ? 0 : ad.getItemCount();
            if (childCount == 0 || itemCount == 0) {
                updateVisibility(false, false);
                return;
            }
            View first = rv.getChildAt(0);
            View last = rv.getChildAt(childCount - 1);
            int firstPos = rv.getChildAdapterPosition(first);
            int lastPos = rv.getChildAdapterPosition(last);
            boolean canUp = firstPos > 0 || (first != null && first.getTop() < rv.getPaddingTop());
            boolean canDown = (lastPos >= 0 && lastPos < itemCount - 1)
                || (last != null && last.getBottom() > rv.getHeight() - rv.getPaddingBottom());
            updateVisibility(canUp, canDown);
            return;
        }
        updateVisibility(scrollable.canScrollVertically(-1), scrollable.canScrollVertically(1));
    }

    public void updateVisibility(boolean canScrollUp, boolean canScrollDown) {
        int topVis = canScrollUp ? View.VISIBLE : View.INVISIBLE;
        if (topView.getVisibility() != topVis) topView.setVisibility(topVis);
        int botVis = canScrollDown ? View.VISIBLE : View.INVISIBLE;
        if (bottomView.getVisibility() != botVis) bottomView.setVisibility(botVis);
    }
}
