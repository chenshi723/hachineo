package ha.chi.neo.ui.widgets;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.drawable.GradientDrawable;
import android.view.Gravity;
import android.widget.LinearLayout;

import ha.chi.neo.ui.theme.NativeTheme;
import ha.chi.neo.ui.theme.SkinPageMetrics;
import ha.chi.neo.ui.theme.SkinRules;

import java.util.HashSet;
import java.util.Set;
import java.util.function.Consumer;

/**
 * 分段选择条轨道视图与整组/单项禁用状态机（从 FormControlsKit.SegmentedBar 拆出，专责轨道自绘与禁用状态重放）。
 */
public final class SegmentTrackView extends LinearLayout {
    /** 分段条整组 + 单项禁用状态机（按选项 ID 记录，选项重建/换肤/切语后自动重放，与 View 解耦可纯 JVM 回归）。 */
    public static final class OptionEnabledState {
        public static final float GROUP_DISABLED_ALPHA = 0.45f;
        public static final float OPTION_DISABLED_ALPHA = 0.38f;
        private boolean groupEnabled = true;
        private final Set<String> disabledIds = new HashSet<>();

        public boolean isGroupEnabled() { return groupEnabled; }
        public void setGroupEnabled(boolean enabled) { groupEnabled = enabled; }
        public void setOptionEnabled(String id, boolean enabled) {
            if (id == null) return;
            if (enabled) disabledIds.remove(id);
            else disabledIds.add(id);
        }
        public boolean isOptionDisabledIndividually(String id) { return id != null && disabledIds.contains(id); }
        public boolean isEffectivelyEnabled(String id) { return groupEnabled && !isOptionDisabledIndividually(id); }
        public float barAlpha() { return groupEnabled ? 1f : GROUP_DISABLED_ALPHA; }
        public float optionAlpha(String id) { return isOptionDisabledIndividually(id) ? OPTION_DISABLED_ALPHA : 1f; }
        public boolean handleOptionClick(String id, Consumer<String> onAccept) {
            if (!isEffectivelyEnabled(id)) return false;
            if (onAccept != null) onAccept.accept(id);
            return true;
        }
    }
    private final GradientDrawable bg = new GradientDrawable();
    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private NativeTheme theme;
    private int cachedShiseOutline;

    SegmentTrackView(Context ctx) {
        super(ctx);
        setOrientation(HORIZONTAL);
        setGravity(Gravity.CENTER_VERTICAL);
        setBackground(bg);
    }

    public static int trackPadDp(SkinRules r, boolean compact) {
        return (r != null && r.isSoftTonal()) ? 0 : (compact ? 2 : 3);
    }

    /** 保持 4 皮肤分段条总高度一致：拾色去掉轨道内边距后，把同等垂直内边距补到选项项上。 */
    public static int itemPadVDp(SkinRules r, boolean compact) {
        int base = compact ? 4 : 5;
        return (r != null && r.isSoftTonal()) ? (base + (compact ? 2 : 3)) : base;
    }

    void cfg(NativeTheme t, boolean compact) {
        theme = t;
        SkinRules r = t.tokens.rules;
        float cr = t.dpF(SkinPageMetrics.segCornerDp(r));
        cachedShiseOutline = r.isSoftTonal() ? SkinPageMetrics.shiseOutlineColor(t.tokens, t.dark) : t.border;
        int p = t.dp(trackPadDp(r, compact));
        if (r.isSoftTonal()) {
            bg.setColor(0);
            bg.setCornerRadius(cr);
            bg.setStroke(t.borderPx(1f), cachedShiseOutline);
            setPadding(p, p, p, p);
            setClipToOutline(true);
        } else {
            bg.setColor(t.tokens.bg3);
            bg.setCornerRadius(cr);
            bg.setStroke(0, 0);
            setPadding(p, p, p, p);
            setClipToOutline(false);
        }
    }

    @Override
    protected void dispatchDraw(Canvas canvas) {
        super.dispatchDraw(canvas);
        if (theme == null || !theme.tokens.rules.isSoftTonal() || getChildCount() < 2) return;
        paint.setStyle(Paint.Style.STROKE);
        paint.setStrokeWidth(theme.borderPx(1f));
        paint.setColor(cachedShiseOutline);
        for (int i = 1; i < getChildCount(); i++) {
            float x = getChildAt(i).getLeft();
            canvas.drawLine(x, 0f, x, getHeight(), paint);
        }
    }
}
