package ha.chi.neo.ui.shell;

import android.app.Activity;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Outline;
import android.graphics.Paint;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewOutlineProvider;
import android.widget.FrameLayout;

import ha.chi.neo.NativeHostBridge;
import ha.chi.neo.ui.drawer.SessionDrawerView;
import ha.chi.neo.ui.theme.NativeTheme;
import ha.chi.neo.ui.theme.ThemePrefs;
import ha.chi.neo.ui.theme.UiColorTokens;
import ha.chi.neo.ui.theme.UiMotion;

/** 左栏的停靠与浮层容器。浮层外缘支持圆角裁切、拖拽放大缩小、双击复位及左右跟手横滑开合。 */
final class NativeWorkspaceDrawerHost {
    static final String KEY_OVERLAY_DRAWER_W = "native_overlay_drawer_w";
    private static final int OVERLAY_SPLIT_HIT_DP = 16;

    private final Activity act;
    final FrameLayout dockedDrawerSlot;
    final FrameLayout overlayLayer;
    private final View scrimView;
    private final FrameLayout overlayPanel;
    private final OverlayDrawerFrame overlayDrawerSlot;
    private final WorkspaceSplitter overlaySplitter;
    private final int[] hitLoc = new int[2];
    private NativeTheme theme;
    private int overlayContainerW, overlayWidthPx, overlaySavedDp, overlayDragPx, splitHitPx;
    private float swipeProgressPx;
    private boolean overlayShown, placementSyncPending, overlayDragActive, swipeActive, swipeOpening, canResizeOverlay, lastRtl, lastDrawerRtl, destroyed;

    NativeWorkspaceDrawerHost(Activity act, NativeTheme theme, Runnable onCloseOverlay) {
        this.act = act;
        this.theme = theme;
        overlaySavedDp = ShellLayoutHelper.parseOverlayDrawerDp(
            NativeHostBridge.readUiPrefs(act).get(KEY_OVERLAY_DRAWER_W));
        dockedDrawerSlot = new FrameLayout(act);
        overlayLayer = new FrameLayout(act);
        overlayLayer.setVisibility(View.GONE);
        scrimView = new View(act);
        scrimView.setOnClickListener(v -> onCloseOverlay.run());
        overlayLayer.addView(scrimView, new FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        overlayPanel = new FrameLayout(act);
        overlayLayer.addView(overlayPanel, new FrameLayout.LayoutParams(
            0, ViewGroup.LayoutParams.MATCH_PARENT, Gravity.START));

        overlayDrawerSlot = new OverlayDrawerFrame(act);
        // Tapping unused panel space must not reach the scrim or chat behind it.
        overlayDrawerSlot.setClickable(true);
        overlayPanel.addView(overlayDrawerSlot, new FrameLayout.LayoutParams(
            0, ViewGroup.LayoutParams.MATCH_PARENT, Gravity.START));

        overlaySplitter = new WorkspaceSplitter(act, false, () -> overlayWidthPx,
            this::onDragWidth, this::onCommitWidth, this::onResetWidth);
        overlaySplitter.setContentDescription(NativeTheme.t("调整会话栏宽度"));
        overlaySplitter.setVisibility(View.GONE);
        overlayPanel.addView(overlaySplitter, new FrameLayout.LayoutParams(
            0, ViewGroup.LayoutParams.MATCH_PARENT, Gravity.END));
        applyTheme(theme);
    }

    int overlayWidthPx() { return overlayWidthPx; }
    boolean isSwipeActive() { return swipeActive; }

    boolean hitOverlaySplitter(float rawX, float rawY) {
        if (overlaySplitter.getVisibility() != View.VISIBLE || overlaySplitter.getWidth() <= 0) return false;
        overlaySplitter.getLocationOnScreen(hitLoc);
        return rawX >= hitLoc[0] && rawX < hitLoc[0] + overlaySplitter.getWidth()
            && rawY >= hitLoc[1] && rawY < hitLoc[1] + overlaySplitter.getHeight();
    }

    float beginSwipeOpen(SessionDrawerView drawer) {
        if (destroyed) return 0f;
        cancelDrag();
        boolean wasVisible = overlayLayer.getVisibility() == View.VISIBLE;
        boolean rtl = overlayLayer.getLayoutDirection() == View.LAYOUT_DIRECTION_RTL;
        float curClosedOffset = wasVisible
            ? Math.max(0f, Math.min(overlayWidthPx, rtl ? overlayPanel.getTranslationX() : -overlayPanel.getTranslationX()))
            : overlayWidthPx;
        float startProgress = Math.max(0f, overlayWidthPx - curClosedOffset);
        swipeActive = true;
        drawer.setDockedMode(false);
        syncParent(drawer, overlayDrawerSlot);
        UiMotion.cancelDrawerAnim(overlayPanel, scrimView);
        overlaySplitter.setVisibility(View.GONE);
        overlayLayer.setVisibility(View.VISIBLE);
        updateSwipeProgress(true, startProgress);
        return startProgress;
    }

    float beginSwipeClose(SessionDrawerView drawer) {
        if (destroyed) return 0f;
        cancelDrag();
        drawer.dismissAccountActions();
        boolean rtl = overlayLayer.getLayoutDirection() == View.LAYOUT_DIRECTION_RTL;
        float startProgress = Math.max(0f, Math.min(overlayWidthPx, rtl ? overlayPanel.getTranslationX() : -overlayPanel.getTranslationX()));
        swipeActive = true;
        swipeOpening = false;
        swipeProgressPx = startProgress;
        UiMotion.cancelDrawerAnim(overlayPanel, scrimView);
        overlaySplitter.setVisibility(View.GONE);
        return startProgress;
    }

    void updateSwipeProgress(boolean opening, float progressPx) {
        if (!swipeActive) return;
        swipeOpening = opening;
        swipeProgressPx = Math.max(0f, Math.min(Math.max(1, overlayWidthPx), progressPx));
        applySwipeVisuals();
    }

    private void applySwipeVisuals() {
        boolean rtl = overlayLayer.getLayoutDirection() == View.LAYOUT_DIRECTION_RTL;
        overlayPanel.setTranslationX(WorkspaceGeometry.swipeTranslationX(swipeOpening, swipeProgressPx, overlayWidthPx, rtl));
        scrimView.setAlpha(WorkspaceGeometry.swipeScrimAlpha(swipeOpening, swipeProgressPx, overlayWidthPx));
    }

    void finishSwipe(boolean open) { finishSwipe(open, 0f); }

    void finishSwipe(boolean open, float velocityPxPerSec) {
        if (!swipeActive) return;
        swipeActive = false;
        overlayShown = open;
        syncSplitterVisibility();
        boolean rtl = overlayLayer.getLayoutDirection() == View.LAYOUT_DIRECTION_RTL;
        UiMotion.drawerSettle(overlayPanel, scrimView, open, rtl, overlayWidthPx, velocityPxPerSec, () -> {
            if (!open && !overlayShown && !swipeActive) overlayLayer.setVisibility(View.GONE);
        });
    }

    void cancelInteractiveSwipe() {
        if (!swipeActive) return;
        swipeActive = false;
        stopAnimationsAndReset();
        syncSplitterVisibility();
        if (!overlayShown) overlayLayer.setVisibility(View.GONE);
    }

    private void stopAnimationsAndReset() {
        UiMotion.cancelDrawerAnim(overlayPanel, scrimView);
        overlayPanel.setTranslationX(0f);
        scrimView.setAlpha(1f);
    }

    private void syncSplitterVisibility() {
        overlaySplitter.setVisibility((overlayShown && !swipeActive && canResizeOverlay) ? View.VISIBLE : View.GONE);
    }

    void syncOverlayWidth(int containerW) {
        int safeContainer = Math.max(0, containerW);
        boolean rtl = overlayLayer.getLayoutDirection() == View.LAYOUT_DIRECTION_RTL;
        if (safeContainer != overlayContainerW || rtl != lastRtl) {
            cancelDrag();
            overlayContainerW = safeContainer;
            lastRtl = rtl;
            overlayDrawerSlot.invalidateOutline();
        }
        applyOverlayWidth();
    }

    private int computeOverlayWidthPx() {
        int wanted = overlayDragActive ? overlayDragPx : theme.dp(overlaySavedDp);
        return ShellLayoutHelper.overlayDrawerWidthPx(overlayContainerW, theme.density, wanted);
    }

    private void applyOverlayWidth() {
        int drawerW = computeOverlayWidthPx();
        overlayWidthPx = drawerW;
        canResizeOverlay = ShellLayoutHelper.canResizeOverlayDrawer(overlayContainerW, theme.density);
        if (!canResizeOverlay && overlayDragActive) cancelDrag();
        int panelW = canResizeOverlay
            ? ShellLayoutHelper.overlayPanelWidthPx(overlayContainerW, drawerW, splitHitPx)
            : drawerW;
        ViewGroup.LayoutParams dlp = overlayDrawerSlot.getLayoutParams();
        if (dlp.width != drawerW) { dlp.width = drawerW; overlayDrawerSlot.setLayoutParams(dlp); }
        ViewGroup.LayoutParams plp = overlayPanel.getLayoutParams();
        if (plp.width != panelW) { plp.width = panelW; overlayPanel.setLayoutParams(plp); }
        syncSplitterVisibility();
        if (swipeActive) {
            swipeProgressPx = Math.max(0f, Math.min(Math.max(1, overlayWidthPx), swipeProgressPx));
            applySwipeVisuals();
        }
    }

    private void onDragWidth(int px) {
        if (destroyed || !overlayShown || swipeActive) return;
        overlayDragActive = true;
        overlayDragPx = px;
        applyOverlayWidth();
    }

    private void onCommitWidth() {
        if (destroyed || !overlayDragActive) return;
        int committedPx = computeOverlayWidthPx();
        overlayDragActive = false;
        if (committedPx > 0) {
            overlaySavedDp = ShellLayoutHelper.clampOverlayDrawerDp(
                Math.round(committedPx / Math.max(1f, theme.density)));
            NativeHostBridge.writeUiPref(act, KEY_OVERLAY_DRAWER_W, String.valueOf(overlaySavedDp));
        }
        applyOverlayWidth();
    }

    private void onResetWidth() {
        if (destroyed || !overlayShown || swipeActive) return;
        cancelDrag();
        overlaySavedDp = ThemePrefs.DEFAULT_DRAWER_W_DP;
        NativeHostBridge.writeUiPref(act, KEY_OVERLAY_DRAWER_W, null);
        applyOverlayWidth();
    }

    void cancelDrag() {
        overlaySplitter.finish(false);
        overlayDragActive = false;
    }

    void destroy() {
        destroyed = true;
        cancelDrag();
        swipeActive = false;
        stopAnimationsAndReset();
    }

    boolean needsDrawerReparent(SessionDrawerView drawer, boolean docked, boolean overlay) {
        return docked ? drawer.getParent() != dockedDrawerSlot : (overlay || swipeActive) && drawer.getParent() != overlayDrawerSlot;
    }

    void schedulePlacementSync(View root, Runnable onSync) {
        if (placementSyncPending) return;
        placementSyncPending = true;
        root.post(() -> { placementSyncPending = false; onSync.run(); });
    }

    void syncDrawerPlacement(SessionDrawerView drawer, boolean docked, boolean overlay) {
        drawer.setDockedMode(docked);
        if (swipeActive && !docked) {
            syncParent(drawer, overlayDrawerSlot);
            return;
        }
        if (swipeActive) cancelInteractiveSwipe();
        // GONE does not detach the view; a separate popup window would otherwise outlive its anchor.
        if ((!docked && !overlay) || !drawer.isShown()) drawer.dismissAccountActions();
        if (docked) syncParent(drawer, dockedDrawerSlot);
        else if (overlay) syncParent(drawer, overlayDrawerSlot);
        boolean drawerRtl = drawer.getLayoutDirection() == View.LAYOUT_DIRECTION_RTL;
        if (drawerRtl != lastDrawerRtl) { lastDrawerRtl = drawerRtl; drawer.applyTheme(theme); }
        if (docked) {
            overlayShown = false;
            cancelDrag();
            syncSplitterVisibility();
            stopAnimationsAndReset();
            overlayLayer.setVisibility(View.GONE);
            return;
        }
        if (overlayShown == overlay) return;
        overlayShown = overlay;
        boolean rtl = overlayLayer.getLayoutDirection() == View.LAYOUT_DIRECTION_RTL;
        if (overlay) {
            syncSplitterVisibility();
            overlayLayer.setVisibility(View.VISIBLE);
            UiMotion.drawerSlideIn(overlayPanel, scrimView, rtl, overlayWidthPx);
        } else {
            cancelDrag();
            syncSplitterVisibility();
            UiMotion.drawerSlideOut(overlayPanel, scrimView, rtl, overlayWidthPx, () -> {
                if (!overlayShown && !swipeActive) overlayLayer.setVisibility(View.GONE);
            });
        }
    }

    void applyTheme(NativeTheme nextTheme) {
        if (nextTheme == null) return;
        theme = nextTheme;
        scrimView.setBackgroundColor(UiColorTokens.drawerScrimColor(theme.dark));
        float cornerPx = theme.dpF(theme.tokens.rules.overlayDrawerRightRoundingDp());
        // 浮层外侧已有暗遮罩分隔，不再额外叠画浅色内描边，避免边缘出现灰亮光带与弧端截断台阶。
        overlayDrawerSlot.setChrome(cornerPx, 0, 0);
        overlaySplitter.applyTheme(theme);
        overlaySplitter.setVerticalInsetPx(Math.round(cornerPx));
        int hit = theme.dp(OVERLAY_SPLIT_HIT_DP);
        if (splitHitPx != hit) {
            splitHitPx = hit;
            ViewGroup.LayoutParams slp = overlaySplitter.getLayoutParams();
            if (slp.width != hit) { slp.width = hit; overlaySplitter.setLayoutParams(slp); }
        }
        applyOverlayWidth();
    }

    private static void syncParent(SessionDrawerView drawer, FrameLayout target) {
        if (drawer.getParent() == target) return;
        if (drawer.getParent() instanceof ViewGroup old) old.removeView(drawer);
        target.addView(drawer, new FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
    }

    /** 手机/窄屏浮层抽屉外框：硬件圆角裁切外侧上下两角。 */
    private static final class OverlayDrawerFrame extends FrameLayout {
        private final Paint borderPaint = new Paint();
        private float cornerRadiusPx;
        private int borderStrokePx, borderColor;

        OverlayDrawerFrame(Context ctx) {
            super(ctx);
            borderPaint.setStyle(Paint.Style.FILL);
            setOutlineProvider(new ViewOutlineProvider() {
                @Override public void getOutline(View view, Outline outline) {
                    int w = view.getWidth(), h = view.getHeight();
                    if (w <= 0 || h <= 0) return;
                    int r = Math.min(Math.round(cornerRadiusPx), Math.min(w, h / 2));
                    if (r <= 0) outline.setRect(0, 0, w, h);
                    else if (view.getLayoutDirection() == LAYOUT_DIRECTION_RTL) outline.setRoundRect(0, 0, w + r, h, r);
                    else outline.setRoundRect(-r, 0, w, h, r);
                }
            });
        }

        void setChrome(float radiusPx, int strokePx, int color) {
            float safeR = Math.max(0f, radiusPx);
            int safeStroke = Math.max(0, strokePx);
            if (Float.compare(cornerRadiusPx, safeR) == 0 && borderStrokePx == safeStroke && borderColor == color) return;
            cornerRadiusPx = safeR;
            borderStrokePx = safeStroke;
            borderColor = color;
            borderPaint.setColor(color);
            setClipToOutline(safeR > 0f);
            invalidateOutline();
            invalidate();
        }

        @Override protected void dispatchDraw(Canvas canvas) {
            super.dispatchDraw(canvas);
            if (borderStrokePx <= 0 || borderColor == 0) return;
            int w = getWidth(), h = getHeight();
            if (w <= 0 || h <= 0) return;
            boolean rtl = getLayoutDirection() == LAYOUT_DIRECTION_RTL;
            float left = rtl ? 0f : Math.max(0f, w - borderStrokePx);
            canvas.drawRect(left, 0f, left + borderStrokePx, h, borderPaint);
        }
    }
}
