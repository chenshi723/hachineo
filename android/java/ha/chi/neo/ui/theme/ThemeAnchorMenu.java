package ha.chi.neo.ui.theme;

import android.content.Context;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.text.TextUtils;
import android.util.DisplayMetrics;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.PopupWindow;
import android.widget.ScrollView;
import android.widget.TextView;

import java.util.List;
import java.util.function.BiFunction;

/**
 * 宽屏（≥680dp 平板/横屏）4 皮肤锚定浮动菜单原语：
 * - 紧贴触发行或按钮上下自动避让弹出（底部空间不足时自动翻到上方，左右严格贴边防裁切）；
 * - 零全屏暗幕，保持聊天主区与侧栏完全可见；窄屏（手机 <680dp）由调用方回退居中轻卡片。
 */
public final class ThemeAnchorMenu {
    private static final int MP = ViewGroup.LayoutParams.MATCH_PARENT;
    private static final int WC = ViewGroup.LayoutParams.WRAP_CONTENT;
    public static final int DEFAULT_WIDTH_DP = 264;
    public static final int MARGIN_DP = 12;
    public static final int GAP_DP = 4;
    public static final int SHADOW_PAD_DP = 8;

    public record MenuItem(String icon, String label, boolean danger, boolean active, Runnable action) {}
    public record AnchorPos(int x, int y, boolean flippedAbove) {}

    public record Built(
        PopupWindow popup, int cardWidthPx, int maxHeightPx, int marginPx, int gapPx, int shadowPadPx
    ) {
        public boolean showAt(View anchor) {
            return showAnchored(popup, anchor, cardWidthPx, maxHeightPx, marginPx, gapPx, shadowPadPx);
        }
    }

    private ThemeAnchorMenu() {}

    /** 纯 JVM 可测：宽屏（≥680dp）且锚点已挂窗时启用贴行浮窗，其余（手机/窄分屏）回退居中卡片。 */
    public static boolean shouldUseAnchorPopover(int screenWidthPx, float density, boolean anchorReady) {
        return anchorReady && screenWidthPx / Math.max(1f, density) >= SkinPageMetrics.SETTINGS_BREAKPOINT_DP;
    }

    /** 纯 JVM 可测：浮窗宽度收敛在 [min(220dp, pref), screenW - 24dp]。 */
    public static int computePopoverWidthPx(int screenWidthPx, float density, int prefWidthDp) {
        float d = Math.max(1f, density);
        int target = Math.round(Math.max(180, prefWidthDp) * d);
        return Math.max(1, Math.min(target, screenWidthPx - Math.round(24f * d)));
    }

    /**
     * 纯 JVM 可测：计算锚定浮窗左上角坐标（卡片可视区域坐标，不含外部阴影留白）。
     * - 窄按钮（anchorW < popW，如编码下拉/⋮）：右缘与按钮对齐向内展开；
     * - 宽列表行（anchorW >= popW，如文件行）：左缘轻缩进贴合文件名；
     * - 纵向优先展开在锚点下方，底部溢出时自动翻到上方，极端矮窗严格夹在安全边距内。
     */
    public static AnchorPos computeAnchorPopupPosition(
        int anchorX, int anchorY, int anchorW, int anchorH,
        int popW, int popH, int screenW, int screenH, int marginPx, int gapPx
    ) {
        return ThemeAnchorBounds.computeAnchorPopupPositionInBounds(
            anchorX, anchorY, anchorW, anchorH, popW, popH,
            new ThemeAnchorBounds.VisibleBounds(0, 0, Math.max(1, screenW), Math.max(1, screenH)),
            marginPx, gapPx);
    }

    public static int effectiveWindowWidthPx(Context ctx, View anchor) {
        View root = anchor != null ? anchor.getRootView() : null;
        if (root != null && root.getWidth() > 0) return root.getWidth();
        return ctx != null && ctx.getResources() != null ? ctx.getResources().getDisplayMetrics().widthPixels : 0;
    }

    public static int effectiveWindowHeightPx(Context ctx, View anchor) {
        View root = anchor != null ? anchor.getRootView() : null;
        if (root != null && root.getHeight() > 0) return root.getHeight();
        return ctx != null && ctx.getResources() != null ? ctx.getResources().getDisplayMetrics().heightPixels : 0;
    }

    public static Built build(
        Context ctx, NativeTheme theme, String title, String subtitle, String headerIcon,
        int prefWidthDp, List<MenuItem> items, BiFunction<PopupWindow, Runnable, Runnable> actionGuard
    ) {
        NativeTheme t = theme != null ? theme : NativeTheme.resolve(ctx, null);
        SkinRules r = t.tokens.rules;
        DisplayMetrics dm = ctx.getResources().getDisplayMetrics();
        int screenW = dm.widthPixels, screenH = dm.heightPixels;
        int cardW = computePopoverWidthPx(screenW, t.density, prefWidthDp > 0 ? prefWidthDp : DEFAULT_WIDTH_DP);
        int marginPx = t.dp(MARGIN_DP);
        int gapPx = t.dp(GAP_DP);
        int shadowPad = t.dp(SHADOW_PAD_DP);
        int maxH = Math.max(t.dp(160), Math.min(t.dp(440), screenH - marginPx * 2));

        FrameLayout outer = new FrameLayout(ctx);
        outer.setClipChildren(false); outer.setClipToPadding(false);
        outer.setPadding(shadowPad, shadowPad, shadowPad, shadowPad);

        LinearLayout card = new LinearLayout(ctx);
        card.setOrientation(LinearLayout.VERTICAL);
        GradientDrawable cardBg = new GradientDrawable();
        cardBg.setColor(t.bg);
        cardBg.setCornerRadius(t.dpF(r.isSoftTonal() ? 20f : 14f));
        int strokeCol = r.isSoftTonal()
            ? ThemeTokens.withAlpha(t.border, t.dark ? 0x66 : 0x4D)
            : t.border;
        cardBg.setStroke(t.borderPx(1f), strokeCol);
        card.setBackground(cardBg);
        card.setClipToOutline(true);
        ThemeDialogHelper.applyLowElevation(card, t.dpF(8f), SkinVisuals.cardShadowColor(r, t.dark));
        outer.addView(card, new FrameLayout.LayoutParams(MP, WC));

        if (title != null && !title.isEmpty()) {
            card.addView(buildHeader(ctx, t, title, subtitle, headerIcon), new LinearLayout.LayoutParams(MP, WC));
            View headDiv = new View(ctx);
            headDiv.setBackgroundColor(t.divider);
            card.addView(headDiv, new LinearLayout.LayoutParams(MP, t.borderPx(1f)));
        }

        ScrollView scroll = new ScrollView(ctx);
        scroll.setOverScrollMode(View.OVER_SCROLL_NEVER);
        scroll.setVerticalScrollBarEnabled(false);
        LinearLayout list = new LinearLayout(ctx);
        list.setOrientation(LinearLayout.VERTICAL);
        list.setPadding(t.dp(6), t.dp(6), t.dp(6), t.dp(6));
        scroll.addView(list, new ViewGroup.LayoutParams(MP, WC));
        card.addView(scroll, new LinearLayout.LayoutParams(MP, WC));

        ThemeDialogControls.ActionGate menuGate = new ThemeDialogControls.ActionGate();
        ThemeAnchorBounds.ManagedPopupWindow pop = new ThemeAnchorBounds.ManagedPopupWindow(outer, cardW + shadowPad * 2, WC, true);
        pop.setActionGate(menuGate);
        ThemeDialogHelper.preparePopupWindow(pop, ctx, null, 0f);

        if (items != null) {
            boolean seenNormal = false, dividedDanger = false;
            int idx = 0;
            for (MenuItem item : items) {
                if (item == null) continue;
                if (item.danger() && seenNormal && !dividedDanger) {
                    dividedDanger = true;
                    View div = new View(ctx);
                    div.setBackgroundColor(t.divider);
                    LinearLayout.LayoutParams dlp = new LinearLayout.LayoutParams(MP, t.borderPx(1f));
                    dlp.setMargins(t.dp(6), t.dp(5), t.dp(6), t.dp(5));
                    list.addView(div, dlp);
                }
                if (!item.danger()) seenNormal = true;
                LinearLayout row = buildRow(ctx, t, pop, item, menuGate, actionGuard);
                LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(MP, WC);
                if (idx > 0 && !item.danger()) rlp.topMargin = t.dp(1);
                list.addView(row, rlp);
                idx++;
            }
        }
        return new Built(pop, cardW, maxH, marginPx, gapPx, shadowPad);
    }

    public static boolean showAnchored(
        PopupWindow pop, View anchor, int cardW, int maxH, int marginPx, int gapPx, int shadowPadPx
    ) {
        if (pop == null || !ThemeAnchorBounds.isAnchorWindowUsable(anchor)) return false;
        View content = pop.getContentView();
        if (content == null) return false;
        Context ctx = anchor.getContext();
        int screenW = effectiveWindowWidthPx(ctx, anchor);
        int screenH = effectiveWindowHeightPx(ctx, anchor);
        ThemeAnchorBounds.VisibleBounds bounds = ThemeAnchorBounds.readVisibleBounds(anchor, screenW, screenH);
        int effMargin = Math.max(marginPx, shadowPadPx);
        int effCardW = ThemeAnchorBounds.clampCardWidth(cardW, bounds, effMargin);
        pop.setWidth(effCardW + shadowPadPx * 2);
        int safeMaxH = ThemeAnchorBounds.clampCardHeight(maxH, bounds, effMargin);
        content.measure(
            View.MeasureSpec.makeMeasureSpec(effCardW + shadowPadPx * 2, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(safeMaxH + shadowPadPx * 2, View.MeasureSpec.AT_MOST));
        int cardH = Math.min(safeMaxH, Math.max(1, content.getMeasuredHeight() - shadowPadPx * 2));
        pop.setHeight(cardH + shadowPadPx * 2);

        int[] loc = new int[2];
        anchor.getLocationInWindow(loc);
        boolean isRtl = anchor.getLayoutDirection() == View.LAYOUT_DIRECTION_RTL;
        AnchorPos pos = ThemeAnchorBounds.computeAnchorPopupPositionInBounds(
            loc[0], loc[1], anchor.getWidth(), anchor.getHeight(),
            effCardW, cardH, bounds, effMargin, gapPx, isRtl);
        Runnable cleanup = ThemeAnchorBounds.attachLifecycleGuards(pop, anchor);
        int winX = ThemeAnchorBounds.computeWindowOffset(pos.x(), shadowPadPx);
        int winY = ThemeAnchorBounds.computeWindowOffset(pos.y(), shadowPadPx);
        try {
            UiOverlayAnim.setPopupDirection(content, pos.flippedAbove());
            pop.showAtLocation(anchor, Gravity.NO_GRAVITY, winX, winY);
            if (!pop.isShowing()) {
                cleanup.run();
                if (pop instanceof ThemeAnchorBounds.ManagedPopupWindow mp) mp.setInternalCleanup(null);
                return false;
            }
            return true;
        } catch (RuntimeException e) {
            cleanup.run();
            if (pop instanceof ThemeAnchorBounds.ManagedPopupWindow mp) mp.setInternalCleanup(null);
            return false;
        }
    }

    private static LinearLayout buildHeader(Context ctx, NativeTheme t, String title, String subtitle, String headerIcon) {
        LinearLayout head = new LinearLayout(ctx);
        head.setOrientation(LinearLayout.HORIZONTAL);
        head.setGravity(Gravity.CENTER_VERTICAL);
        head.setPadding(t.dp(12), t.dp(10), t.dp(12), t.dp(9));

        if (headerIcon != null && !headerIcon.isEmpty()) {
            FrameLayout badge = new FrameLayout(ctx);
            GradientDrawable bg = new GradientDrawable();
            bg.setColor(SkinPageMetrics.sectionIconBgColor(t.tokens, t.accent));
            bg.setCornerRadius(t.dpF(8f));
            badge.setBackground(bg);
            ImageView iv = new ImageView(ctx);
            iv.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
            ThemeIcons.applyTo(iv, headerIcon, t.accent);
            badge.addView(iv, new FrameLayout.LayoutParams(t.dp(14), t.dp(14), Gravity.CENTER));
            LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(t.dp(26), t.dp(26));
            blp.setMarginEnd(t.dp(9));
            head.addView(badge, blp);
        }

        LinearLayout col = new LinearLayout(ctx);
        col.setOrientation(LinearLayout.VERTICAL);
        TextView tv = ThemeDialogControls.makeText(ctx, t, 13.5f, true, t.fg);
        tv.setSingleLine(true); tv.setEllipsize(TextUtils.TruncateAt.END);
        tv.setText(title);
        col.addView(tv, new LinearLayout.LayoutParams(MP, WC));

        if (subtitle != null && !subtitle.isEmpty()) {
            TextView sub = ThemeDialogControls.makeText(ctx, t, 11f, false, t.fgMuted);
            sub.setTypeface(t.monoTypeface);
            sub.setSingleLine(true); sub.setEllipsize(TextUtils.TruncateAt.START);
            sub.setText(subtitle);
            LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(MP, WC);
            slp.topMargin = t.dp(2);
            col.addView(sub, slp);
        }
        head.addView(col, new LinearLayout.LayoutParams(0, WC, 1f));
        return head;
    }

    private static LinearLayout buildRow(
        Context ctx, NativeTheme t, PopupWindow pop, MenuItem item,
        ThemeDialogControls.ActionGate menuGate, BiFunction<PopupWindow, Runnable, Runnable> actionGuard
    ) {
        LinearLayout row = new LinearLayout(ctx);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setMinimumHeight(t.dp(40));
        row.setPadding(t.dp(10), t.dp(8), t.dp(10), t.dp(8));
        row.setClickable(true); row.setFocusable(true); row.setStateListAnimator(null);

        boolean danger = item.danger(), active = item.active();
        int idleCol = active ? ThemeTokens.withAlpha(t.accent, t.dark ? 0x24 : 0x14) : Color.TRANSPARENT;
        int pressCol = danger
            ? ThemeTokens.withAlpha(t.errColor, t.dark ? 0x28 : 0x16)
            : ThemeTokens.withAlpha(active ? t.accent : t.fg, t.dark ? 0x26 : 0x12);
        row.setBackground(ThemeDialogControls.makePressableBg(idleCol, pressCol, 0, 0, t.dpF(10f)));

        if (item.icon() != null && !item.icon().isEmpty()) {
            ImageView iv = new ImageView(ctx);
            iv.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
            ThemeIcons.applyTo(iv, item.icon(), danger ? t.errColor : (active ? t.accent : t.fgSub));
            LinearLayout.LayoutParams ilp = new LinearLayout.LayoutParams(t.dp(17), t.dp(17));
            ilp.setMarginEnd(t.dp(10));
            row.addView(iv, ilp);
        }

        TextView lbl = ThemeDialogControls.makeText(ctx, t, 14f, active,
            danger ? t.errColor : (active ? t.accent : t.fg));
        lbl.setSingleLine(true); lbl.setEllipsize(TextUtils.TruncateAt.END);
        lbl.setText(item.label() == null ? "" : item.label());
        row.addView(lbl, new LinearLayout.LayoutParams(0, WC, 1f));

        if (active) {
            ImageView ck = new ImageView(ctx);
            ck.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
            ThemeIcons.applyTo(ck, "ic_check", t.accent);
            LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(t.dp(15), t.dp(15));
            clp.setMarginStart(t.dp(8));
            row.addView(ck, clp);
        }

        Runnable run = ThemeAnchorBounds.wrapMenuAction(pop, item.action(), menuGate, actionGuard);
        row.setOnClickListener(v -> run.run());
        return row;
    }
}
