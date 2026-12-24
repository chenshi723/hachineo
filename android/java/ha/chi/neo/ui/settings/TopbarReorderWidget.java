package ha.chi.neo.ui.settings;

import android.content.Context;
import android.graphics.drawable.GradientDrawable;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewParent;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import ha.chi.neo.ui.model.SettingsGeneralModels.TopbarConfig;
import ha.chi.neo.ui.theme.NativeTheme;
import ha.chi.neo.ui.theme.SkinPageMetrics;
import ha.chi.neo.ui.theme.SkinRules;
import ha.chi.neo.ui.theme.ThemeIcons;
import ha.chi.neo.ui.theme.UiMotion;
import ha.chi.neo.ui.widgets.FormControlsKit;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;

/**
 * 顶栏 5 键分组拖拽重排控件（常驻 / 收进 ⋯ / 隐藏 + ic_drag_grip 组内拖拽 + 无障碍上移/下移回退）。
 */
public final class TopbarReorderWidget extends LinearLayout {
    private static final int MP = ViewGroup.LayoutParams.MATCH_PARENT, WC = ViewGroup.LayoutParams.WRAP_CONTENT;

    private final Consumer<TopbarConfig> onChange;
    private final GradientDrawable containerBg = new GradientDrawable();
    private final List<RowHolder> rows = new ArrayList<>(5);
    private final List<View> dividers = new ArrayList<>(4);

    private NativeTheme theme;
    private TopbarConfig config = TopbarConfig.DEFAULT;
    private DragState drag;

    public TopbarReorderWidget(Context ctx, NativeTheme theme, Consumer<TopbarConfig> onChange) {
        super(ctx);
        this.theme = theme; this.onChange = onChange;
        setOrientation(VERTICAL); setClipChildren(false); setClipToPadding(false); setBackground(containerBg);
        rebuild(); applyTheme(theme);
    }

    public void setConfig(TopbarConfig next) {
        TopbarConfig resolved = next == null ? TopbarConfig.DEFAULT : next;
        if (resolved.equals(config) && !rows.isEmpty()) return;
        cancelDrag(false); config = resolved; rebuild();
    }

    @Override protected void onDetachedFromWindow() { cancelDrag(false); super.onDetachedFromWindow(); }

    public void applyTheme(NativeTheme nextTheme) {
        if (nextTheme == null) return;
        theme = nextTheme;
        SkinRules r = theme.tokens.rules;
        containerBg.setColor(SkinPageMetrics.panelBgColor(theme.tokens, theme.dark));
        containerBg.setCornerRadius(theme.dpF(10f));
        containerBg.setStroke(theme.borderPx(1f), r.isSoftTonal() ? theme.tokens.borderSubtle : theme.border);
        setClipToOutline(true);
        styleRowsAndDividers();
    }

    public void refreshLanguage() {
        List<FormControlsKit.SegmentedBar.Option> opts = buildStateOptions();
        for (RowHolder rh : rows) {
            rh.grip.setContentDescription(NativeTheme.t("拖动换顺序"));
            rh.nameTv.setText(NativeTheme.t(labelKeyFor(rh.id)));
            rh.upBtn.setContentDescription(NativeTheme.t("上移"));
            rh.downBtn.setContentDescription(NativeTheme.t("下移"));
            rh.stateSeg.setOptions(opts); rh.stateSeg.setSelected(rh.state);
        }
        styleRowsAndDividers();
    }

    private void rebuild() {
        removeAllViews(); rows.clear(); dividers.clear();
        Context ctx = getContext();
        List<String> ordered = config.groupedOrder();
        List<FormControlsKit.SegmentedBar.Option> opts = buildStateOptions();
        String prevGroup = "";
        for (int i = 0; i < ordered.size(); i++) {
            String id = ordered.get(i), state = config.stateOf(id);
            boolean boundary = !prevGroup.isEmpty() && !prevGroup.equals(state);
            prevGroup = state;
            if (i > 0) {
                View div = new View(ctx); div.setTag(boundary ? Boolean.TRUE : Boolean.FALSE);
                addView(div, new LayoutParams(MP, theme.borderPx(boundary ? 2f : 1f)));
                dividers.add(div);
            }
            List<String> grp = config.groupItems(state);
            int idx = grp.indexOf(id);
            RowHolder rh = buildRow(ctx, id, state, idx > 0, idx >= 0 && idx < grp.size() - 1, opts);
            rows.add(rh); addView(rh.root, new LayoutParams(MP, WC));
        }
        styleRowsAndDividers();
    }

    private RowHolder buildRow(
        Context ctx, String id, String state, boolean canUp, boolean canDown,
        List<FormControlsKit.SegmentedBar.Option> opts
    ) {
        ResponsiveRow root = new ResponsiveRow(ctx, theme);
        root.setTag(id);

        LinearLayout top = new LinearLayout(ctx);
        top.setOrientation(HORIZONTAL); top.setGravity(Gravity.CENTER_VERTICAL); top.setClipChildren(false);

        ImageView grip = makeIcon(ctx, NativeTheme.t("拖动换顺序"), theme.dp(6), false);
        top.addView(grip, new LayoutParams(theme.dp(30), theme.dp(34)));

        ImageView icon = makeIcon(ctx, null, 0, false);
        top.addView(icon, lp(theme.dp(18), theme.dp(18), theme.dp(2), theme.dp(8)));

        TextView nameTv = new TextView(ctx);
        nameTv.setIncludeFontPadding(false); nameTv.setSingleLine(true);
        nameTv.setEllipsize(TextUtils.TruncateAt.END); nameTv.setText(NativeTheme.t(labelKeyFor(id)));
        top.addView(nameTv, new LayoutParams(0, WC, 1f));

        ImageView upBtn = makeIcon(ctx, NativeTheme.t("上移"), theme.dp(5), true);
        upBtn.setEnabled(canUp); upBtn.setOnClickListener(v -> emitConfig(config.moveWithinGroup(id, -1)));
        top.addView(upBtn, lp(theme.dp(26), theme.dp(26), theme.dp(2), 0));

        ImageView downBtn = makeIcon(ctx, NativeTheme.t("下移"), theme.dp(5), true);
        downBtn.setEnabled(canDown); downBtn.setOnClickListener(v -> emitConfig(config.moveWithinGroup(id, 1)));
        top.addView(downBtn, lp(theme.dp(26), theme.dp(26), theme.dp(2), 0));

        FormControlsKit.SegmentedBar seg = new FormControlsKit.SegmentedBar(ctx, theme);
        seg.setOptions(opts); seg.setSelected(state);
        seg.setOnSelect(nextState -> emitConfig(config.setState(id, nextState)));

        root.setParts(top, seg);
        RowHolder rh = new RowHolder(id, state, root, grip, icon, nameTv, upBtn, downBtn, seg, canUp, canDown);
        grip.setOnTouchListener((v, ev) -> handleGripTouch(rh, ev));
        return rh;
    }

    private void styleRowsAndDividers() {
        if (theme == null) return;
        int rowBg = SkinPageMetrics.panelBgColor(theme.tokens, theme.dark);
        for (View d : dividers) {
            boolean boundary = Boolean.TRUE.equals(d.getTag());
            d.setBackgroundColor(boundary ? theme.border : theme.divider);
            ViewGroup.LayoutParams lp = d.getLayoutParams();
            if (lp != null) lp.height = theme.borderPx(boundary ? 2f : 1f);
        }
        for (RowHolder rh : rows) {
            boolean off = TopbarConfig.STATE_OFF.equals(rh.state);
            rh.root.setTheme(theme); rh.root.setBackgroundColor(rowBg);
            rh.root.setPadding(theme.dp(4), theme.dp(6), theme.dp(8), theme.dp(6));
            ThemeIcons.applyTo(rh.grip, "ic_drag_grip", theme.tokens.fg3Decor);
            ThemeIcons.applyTo(rh.icon, iconNameFor(rh.id), theme.fgSub);
            rh.icon.setAlpha(off ? 0.5f : 1f);
            rh.nameTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, theme.uiSp(14f));
            rh.nameTv.setTypeface(theme.uiTypeface); rh.nameTv.setTextColor(theme.fg); rh.nameTv.setAlpha(off ? 0.5f : 1f);
            ThemeIcons.applyTo(rh.upBtn, "ic_arrow_up", theme.fgSub);
            ThemeIcons.applyTo(rh.downBtn, "ic_arrow_down", theme.fgSub);
            rh.upBtn.setAlpha(rh.canUp ? 0.85f : 0.25f); rh.downBtn.setAlpha(rh.canDown ? 0.85f : 0.25f);
            rh.stateSeg.applyTheme(theme);
        }
    }

    private boolean handleGripTouch(RowHolder rh, MotionEvent ev) {
        int action = ev.getActionMasked();
        if (action == MotionEvent.ACTION_DOWN) {
            if (drag != null) return false;
            int idx = rows.indexOf(rh);
            if (idx < 0) return false;
            int gStart = idx, gEnd = idx;
            while (gStart > 0 && rows.get(gStart - 1).state.equals(rh.state)) gStart--;
            while (gEnd < rows.size() - 1 && rows.get(gEnd + 1).state.equals(rh.state)) gEnd++;
            if (gStart == gEnd) return false;
            disallowParent(true);
            drag = new DragState(rh, idx, idx, gStart, gEnd, ev.getRawY(), estimateStepPx(idx, gStart, gEnd));
            rh.root.setTranslationZ(theme.dpF(4f)); rh.root.setBackgroundColor(theme.tokens.bg3);
            return true;
        }
        if (drag == null || drag.holder != rh) return false;
        if (action == MotionEvent.ACTION_MOVE) {
            float dy = ev.getRawY() - drag.downRawY;
            float lo = (drag.groupStart - drag.fromIdx) * drag.stepPx - drag.stepPx * 0.4f;
            float hi = (drag.groupEnd - drag.fromIdx) * drag.stepPx + drag.stepPx * 0.4f;
            float clamped = Math.max(lo, Math.min(hi, dy));
            rh.root.setTranslationY(clamped);
            int target = Math.max(drag.groupStart, Math.min(drag.groupEnd,
                drag.fromIdx + Math.round(clamped / Math.max(1f, drag.stepPx))));
            if (target != drag.toIdx) { drag.toIdx = target; animateDisplacedRows(drag); }
            return true;
        }
        if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
            cancelDrag(action == MotionEvent.ACTION_UP);
            return true;
        }
        return false;
    }

    private void animateDisplacedRows(DragState d) {
        boolean animate = UiMotion.enabled();
        for (int j = d.groupStart; j <= d.groupEnd; j++) {
            if (j == d.fromIdx) continue;
            View v = rows.get(j).root;
            float y = (d.fromIdx < j && j <= d.toIdx) ? -d.stepPx : ((d.toIdx <= j && j < d.fromIdx) ? d.stepPx : 0f);
            v.animate().cancel();
            if (animate) v.animate().translationY(y).setDuration(120L).start(); else v.setTranslationY(y);
        }
    }

    private void cancelDrag(boolean commit) {
        DragState d = drag;
        if (d == null) return;
        drag = null; disallowParent(false);
        int rowBg = theme != null ? SkinPageMetrics.panelBgColor(theme.tokens, theme.dark) : 0;
        for (RowHolder rh : rows) {
            rh.root.animate().cancel(); rh.root.setTranslationY(0f);
            rh.root.setTranslationZ(0f); rh.root.setBackgroundColor(rowBg);
        }
        if (commit && d.toIdx != d.fromIdx) {
            emitConfig(config.reorder(d.holder.state, d.fromIdx - d.groupStart, d.toIdx - d.groupStart));
        }
    }

    private float estimateStepPx(int idx, int gStart, int gEnd) {
        if (idx + 1 <= gEnd) { float d = rows.get(idx + 1).root.getTop() - rows.get(idx).root.getTop(); if (d > 0f) return d; }
        if (idx - 1 >= gStart) { float d = rows.get(idx).root.getTop() - rows.get(idx - 1).root.getTop(); if (d > 0f) return d; }
        return Math.max(theme.dp(44), rows.get(idx).root.getHeight());
    }

    private void disallowParent(boolean disallow) { ViewParent p = getParent(); if (p != null) p.requestDisallowInterceptTouchEvent(disallow); }

    private void emitConfig(TopbarConfig next) {
        cancelDrag(false);
        if (next == null || next.equals(config)) return;
        config = next; rebuild();
        if (onChange != null) onChange.accept(config);
    }

    private static List<FormControlsKit.SegmentedBar.Option> buildStateOptions() {
        return List.of(
            new FormControlsKit.SegmentedBar.Option(TopbarConfig.STATE_PIN, NativeTheme.t("常驻")),
            new FormControlsKit.SegmentedBar.Option(TopbarConfig.STATE_FOLD, NativeTheme.t("收进 ⋯")),
            new FormControlsKit.SegmentedBar.Option(TopbarConfig.STATE_OFF, NativeTheme.t("隐藏")));
    }

    private static LayoutParams lp(int w, int h, int ms, int me) {
        LayoutParams p = new LayoutParams(w, h); p.setMarginStart(ms); p.setMarginEnd(me); return p;
    }

    private static ImageView makeIcon(Context ctx, String desc, int pad, boolean clickable) {
        ImageView iv = new ImageView(ctx); iv.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
        if (desc != null) iv.setContentDescription(desc);
        if (pad > 0) iv.setPadding(pad, pad, pad, pad);
        iv.setClickable(clickable); iv.setFocusable(clickable); iv.setStateListAnimator(null);
        return iv;
    }

    static String labelKeyFor(String id) {
        return id == null ? "" : switch (id) {
            case "files" -> "文件浏览器"; case "term" -> "终端"; case "web" -> "浏览器";
            case "palette" -> "命令面板"; case "new" -> "新会话"; default -> id;
        };
    }

    static String iconNameFor(String id) {
        return id == null ? "ic_settings" : switch (id) {
            case "files" -> "ic_folder"; case "term" -> "ic_term"; case "web" -> "ic_tool_web";
            case "palette" -> "ic_palette"; case "new" -> "ic_plus"; default -> "ic_settings";
        };
    }

    private static final class DragState {
        final RowHolder holder; final int fromIdx, groupStart, groupEnd; final float downRawY, stepPx; int toIdx;
        DragState(RowHolder h, int from, int to, int s, int e, float y, float step) {
            holder = h; fromIdx = from; toIdx = to; groupStart = s; groupEnd = e; downRawY = y; stepPx = step;
        }
    }

    private record RowHolder(String id, String state, ResponsiveRow root, ImageView grip, ImageView icon,
        TextView nameTv, ImageView upBtn, ImageView downBtn, FormControlsKit.SegmentedBar stateSeg, boolean canUp, boolean canDown) {}

    private static final class ResponsiveRow extends LinearLayout {
        private NativeTheme theme; private View headPart, segPart; private boolean stacked;
        ResponsiveRow(Context ctx, NativeTheme t) {
            super(ctx); theme = t; setOrientation(HORIZONTAL); setGravity(Gravity.CENTER_VERTICAL);
            setBaselineAligned(false); setClipChildren(false);
        }
        void setTheme(NativeTheme t) { theme = t; }
        void setParts(View head, View seg) {
            headPart = head; segPart = seg;
            addView(head, new LayoutParams(0, WC, 1f));
            addView(seg, lp(WC, WC, theme.dp(8), 0));
        }
        @Override protected void onMeasure(int ws, int hs) {
            float d = theme != null ? theme.density : getResources().getDisplayMetrics().density;
            int wPx = MeasureSpec.getMode(ws) == MeasureSpec.UNSPECIFIED ? getResources().getDisplayMetrics().widthPixels : MeasureSpec.getSize(ws);
            boolean nextStack = (wPx / Math.max(1f, d)) < 430f;
            if (nextStack != stacked && headPart != null && segPart != null) {
                stacked = nextStack; setOrientation(stacked ? VERTICAL : HORIZONTAL);
                setGravity(stacked ? Gravity.START : Gravity.CENTER_VERTICAL);
                LayoutParams hlp = (LayoutParams) headPart.getLayoutParams(), slp = (LayoutParams) segPart.getLayoutParams();
                if (stacked) { hlp.width = MP; hlp.weight = 0f; slp.width = WC; slp.setMarginStart(Math.round(30f * d)); slp.topMargin = Math.round(6f * d); }
                else { hlp.width = 0; hlp.weight = 1f; slp.width = WC; slp.setMarginStart(Math.round(8f * d)); slp.topMargin = 0; }
            }
            super.onMeasure(ws, hs);
        }
    }
}
