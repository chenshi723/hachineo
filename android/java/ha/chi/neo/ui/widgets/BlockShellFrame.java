package ha.chi.neo.ui.widgets;

import android.content.Context;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

import ha.chi.neo.ui.theme.NativeTheme;
import ha.chi.neo.ui.theme.UiColorTokens;

/**
 * 护栏 2：单块防爆舱固定外框（BlockShellFrame）。
 * - 固定包裹每个 Block ViewHolder：contentView + 首次熔断时按需懒建的 fallbackBox / devBadgeView；
 * - 每次 bind 开头必须调用 resetForBind() 强制复位，根治 ViewHolder 复用降级污染；
 * - 提供无业务引用的 CollapsibleContent 可逆折叠原语，供折叠型行统一处理隐藏/恢复与选区重锁；
 * - 严禁在本类及任何子 View 上调用 setTextIsSelectable。
 */
public final class BlockShellFrame extends FrameLayout {
    /** 纯 JVM 可测防爆舱状态机（BlockShellFrame 运行期与纯 JVM 复位单测共用同一逻辑）。 */
    public static final class CircuitState {
        public boolean contentVisible;
        public boolean fallbackVisible;
        public boolean devBadgeVisible;
        public boolean tripped;
        public String fallbackText = "";
        public String devBadgeText = "";

        public void resetForBind(boolean hasContent) {
            tripped = !hasContent;
            contentVisible = hasContent;
            fallbackVisible = !hasContent;
            devBadgeVisible = false;
            fallbackText = "";
            devBadgeText = "";
        }

        public void trip(String blockType, String plainText, boolean devMode) {
            tripped = true;
            contentVisible = false;
            fallbackVisible = true;
            String safeType = blockType == null || blockType.isEmpty() ? "unknown" : blockType;
            fallbackText = plainText == null || plainText.isEmpty() ? ("[" + safeType + "]") : plainText;
            devBadgeVisible = devMode;
            devBadgeText = devMode ? ("[降级: " + safeType + "]") : "";
        }
    }

    /**
     * 无业务引用的可逆折叠状态机与视图辅助（纯 JVM 可测）：
     * - collapse：设 GONE、高度置 0、清空 padding；
     * - restore：恢复 VISIBLE 与 WRAP_CONTENT，返回 true 提示调用方恢复各自 padding；
     * - reapplySelectionOnly：仅选区 payload 且仍折叠时重锁 GONE，防止 resetForBind 误撑开。
     */
    public static final class CollapsibleContent {
        public enum Action { NO_CHANGE, COLLAPSE, RESTORE, REASSERT_HIDDEN }

        private boolean collapsed;

        public boolean isCollapsed() {
            return collapsed;
        }

        public Action resolveTransition(boolean shouldCollapse) {
            if (shouldCollapse) {
                if (!collapsed) {
                    collapsed = true;
                    return Action.COLLAPSE;
                }
                return Action.REASSERT_HIDDEN;
            }
            if (collapsed) {
                collapsed = false;
                return Action.RESTORE;
            }
            return Action.NO_CHANGE;
        }

        public boolean shouldHideOnSelectionOnlyPayload() {
            return collapsed;
        }

        public boolean sync(View view, boolean shouldCollapse) {
            Action act = resolveTransition(shouldCollapse);
            if (view == null) return act == Action.RESTORE;
            if (act == Action.COLLAPSE) {
                if (view.getVisibility() != View.GONE) view.setVisibility(View.GONE);
                ViewGroup.LayoutParams lp = view.getLayoutParams();
                if (lp != null && lp.height != 0) {
                    lp.height = 0;
                    view.setLayoutParams(lp);
                }
                view.setPadding(0, 0, 0, 0);
                return false;
            }
            if (act == Action.REASSERT_HIDDEN) {
                if (view.getVisibility() != View.GONE) view.setVisibility(View.GONE);
                return false;
            }
            if (view.getVisibility() != View.VISIBLE) view.setVisibility(View.VISIBLE);
            if (act == Action.RESTORE) {
                ViewGroup.LayoutParams lp = view.getLayoutParams();
                if (lp != null && lp.height != ViewGroup.LayoutParams.WRAP_CONTENT) {
                    lp.height = ViewGroup.LayoutParams.WRAP_CONTENT;
                    view.setLayoutParams(lp);
                }
                return true;
            }
            return false;
        }

        public void reapplySelectionOnly(View view) {
            if (shouldHideOnSelectionOnlyPayload() && view != null && view.getVisibility() != View.GONE) {
                view.setVisibility(View.GONE);
            }
        }
    }

    private final View contentView;
    private LinearLayout fallbackBox;
    private TextView devBadgeView;
    private TextView fallbackView;
    private final CircuitState circuit = new CircuitState();
    private GradientDrawable fbBg;
    private NativeTheme boundTheme;
    private NativeTheme fallbackStyledTheme;

    /** 纯 JVM 可测边距保留辅助方法（避免 JVM 单测直接实例化 android.jar Stub! MarginLayoutParams）。 */
    public static int[] resolveContentMargins(boolean hasMargins, int l, int t, int r, int b) {
        return hasMargins ? new int[] { l, t, r, b } : new int[] { 0, 0, 0, 0 };
    }

    public BlockShellFrame(Context ctx, View contentView, NativeTheme theme) {
        super(ctx);
        this.contentView = contentView;
        this.boundTheme = theme;
        setLayoutParams(new ViewGroup.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        if (contentView != null) {
            ViewGroup.LayoutParams existing = contentView.getLayoutParams();
            LayoutParams clp;
            if (existing instanceof LayoutParams flp) {
                clp = flp;
            } else if (existing instanceof ViewGroup.MarginLayoutParams mlp) {
                clp = new LayoutParams(mlp.width, mlp.height);
                int[] m = resolveContentMargins(true, mlp.leftMargin, mlp.topMargin, mlp.rightMargin, mlp.bottomMargin);
                clp.setMargins(m[0], m[1], m[2], m[3]);
            } else if (existing != null) {
                clp = new LayoutParams(existing.width, existing.height);
            } else {
                clp = new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT);
            }
            addView(contentView, clp);
        }
    }

    private void ensureFallbackViews() {
        if (fallbackBox != null) return;
        Context ctx = getContext();
        NativeTheme theme = boundTheme != null ? boundTheme : NativeTheme.defaultTheme(ctx);
        fbBg = new GradientDrawable();
        fallbackBox = new LinearLayout(ctx);
        fallbackBox.setOrientation(LinearLayout.VERTICAL);
        fallbackBox.setPadding(theme.dp(14), theme.dp(10), theme.dp(14), theme.dp(10));
        fallbackBox.setVisibility(View.GONE);
        fallbackBox.setBackground(fbBg);
        LayoutParams flp = new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT);
        flp.setMargins(theme.dp(14), theme.dp(4), theme.dp(14), theme.dp(4));
        addView(fallbackBox, flp);

        devBadgeView = new TextView(ctx);
        devBadgeView.setTextColor(UiColorTokens.DEV_BADGE_FG);
        devBadgeView.setTextSize(TypedValue.COMPLEX_UNIT_SP, theme.uiSp(11f));
        devBadgeView.setTypeface(theme.uiBoldTypeface);
        devBadgeView.setPadding(theme.dp(8), theme.dp(2), theme.dp(8), theme.dp(2));
        GradientDrawable badgeBg = new GradientDrawable();
        badgeBg.setColor(UiColorTokens.DEV_BADGE_BG);
        badgeBg.setCornerRadius(theme.dpF(6));
        devBadgeView.setBackground(badgeBg);
        devBadgeView.setVisibility(View.GONE);
        LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        blp.bottomMargin = theme.dp(6);
        blp.gravity = Gravity.START;
        fallbackBox.addView(devBadgeView, blp);

        fallbackView = new TextView(ctx);
        fallbackView.setTextSize(TypedValue.COMPLEX_UNIT_SP, theme.readSp(14f * theme.fontScale));
        fallbackView.setTypeface(theme.uiTypeface);
        fallbackView.setLineSpacing(theme.dpF(3), 1.15f);
        fallbackBox.addView(fallbackView, new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));
        applyFallbackTheme(theme);
    }

    public View contentView() {
        return contentView;
    }

    public boolean isTripped() {
        return circuit.tripped;
    }

    /** 每次 2 参 / 3 参 onBindViewHolder 开头强制复位，防止上一复用项的降级状态残留。 */
    public void resetForBind() {
        circuit.resetForBind(contentView != null);
        if (contentView != null) {
            int cv = circuit.contentVisible ? View.VISIBLE : View.GONE;
            if (contentView.getVisibility() != cv) contentView.setVisibility(cv);
        }
        if (circuit.fallbackVisible) ensureFallbackViews();
        if (fallbackBox != null) {
            int fv = circuit.fallbackVisible ? View.VISIBLE : View.GONE;
            if (fallbackBox.getVisibility() != fv) fallbackBox.setVisibility(fv);
            int bv = circuit.devBadgeVisible ? View.VISIBLE : View.GONE;
            if (devBadgeView.getVisibility() != bv) devBadgeView.setVisibility(bv);
        }
    }

    /** 熔断降级：隐藏受损正文视图，展示兜底纯文本（开发版附带红色降级角标）。 */
    public void showFallback(String blockType, String plainText, boolean devMode) {
        circuit.trip(blockType, plainText, devMode);
        ensureFallbackViews();
        if (contentView != null) contentView.setVisibility(View.GONE);
        fallbackBox.setVisibility(View.VISIBLE);
        fallbackView.setText(circuit.fallbackText);
        if (circuit.devBadgeVisible) {
            devBadgeView.setText(circuit.devBadgeText);
            devBadgeView.setVisibility(View.VISIBLE);
        } else {
            devBadgeView.setVisibility(View.GONE);
        }
    }

    public void applyTheme(NativeTheme theme) {
        if (theme == null || boundTheme == theme) return;
        boundTheme = theme;
        if (fallbackBox != null) applyFallbackTheme(theme);
    }

    private void applyFallbackTheme(NativeTheme theme) {
        if (theme == null || fallbackBox == null || fallbackStyledTheme == theme) return;
        fallbackStyledTheme = theme;
        float borderDp = theme.tokens.borderCardDp;
        fbBg.setColor(theme.tokens.bg2);
        fbBg.setCornerRadius(theme.dpF(theme.tokens.cornerCardDp));
        if (borderDp <= 0f) {
            fbBg.setStroke(0, 0);
        } else {
            fbBg.setStroke(theme.borderPx(borderDp), theme.tokens.borderSubtle);
        }
        fallbackBox.setBackground(fbBg);
        fallbackBox.setPadding(theme.dp(14), theme.dp(10), theme.dp(14), theme.dp(10));
        fallbackView.setTextColor(theme.fgSub);
        fallbackView.setTypeface(theme.uiTypeface);
        fallbackView.setTextSize(TypedValue.COMPLEX_UNIT_SP, theme.readSp(14f * theme.fontScale));
        devBadgeView.setTextSize(TypedValue.COMPLEX_UNIT_SP, theme.uiSp(11f));
        devBadgeView.setTypeface(theme.uiBoldTypeface);
    }
}
