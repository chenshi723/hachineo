package ha.chi.neo.ui.pages;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.drawable.GradientDrawable;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.TextView;

import ha.chi.neo.ui.theme.NativeTheme;
import ha.chi.neo.ui.widgets.PageShellKit;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;

/** 会话管理页专用的横滚胶囊条：筛选胶囊与操作胶囊并排显示，复用同一套皮肤胶囊样式并统一间距。 */
final class SessionsChipStrip extends HorizontalScrollView {
    private static final int WC = ViewGroup.LayoutParams.WRAP_CONTENT;

    record FilterSpec(String id, String label) {}
    record ActionSpec(String id, String label, boolean active, Runnable onClick) {}

    private static final class Entry {
        final String id;
        final boolean isAction;
        final TextView view;
        final GradientDrawable bg = new GradientDrawable();
        boolean active;
        Runnable actionRun;

        Entry(String id, boolean isAction, TextView view) {
            this.id = id;
            this.isAction = isAction;
            this.view = view;
        }
    }

    private final LinearLayout row;
    private final List<Entry> entries = new ArrayList<>();
    private NativeTheme theme;
    private Consumer<String> onFilterSelect;
    private List<FilterSpec> filters = List.of();
    private List<ActionSpec> actions = List.of();
    private List<String> layoutKey = List.of();
    private String activeFilterId = "all";

    SessionsChipStrip(Context ctx, NativeTheme theme) {
        super(ctx);
        this.theme = theme;
        setHorizontalScrollBarEnabled(false);
        setOverScrollMode(OVER_SCROLL_NEVER);
        row = new LinearLayout(ctx);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        addView(row, new LayoutParams(WC, WC));
    }

    void setOnFilterSelect(Consumer<String> cb) { onFilterSelect = cb; }

    void applyTheme(NativeTheme next) {
        if (next == null) return;
        theme = next;
        syncStyles();
    }

    void update(List<FilterSpec> nextFilters, String activeId, List<ActionSpec> nextActions) {
        filters = nextFilters == null ? List.of() : List.copyOf(nextFilters);
        actions = nextActions == null ? List.of() : List.copyOf(nextActions);
        String prevActive = activeFilterId;
        activeFilterId = activeId == null ? "" : activeId;
        List<String> key = buildLayoutKey(filters, actions);
        if (!key.equals(layoutKey)) {
            layoutKey = key;
            rebuild();
        } else {
            syncActionBindings();
        }
        syncStyles();
        if (!activeFilterId.equals(prevActive)) scrollActiveIntoView();
    }

    private void rebuild() {
        row.removeAllViews();
        entries.clear();
        int idx = 0;
        for (FilterSpec f : filters) {
            Entry e = makeEntry(f.id(), f.label(), false, idx++);
            e.view.setOnClickListener(v -> {
                activeFilterId = e.id;
                syncStyles();
                scrollActiveIntoView();
                if (onFilterSelect != null) onFilterSelect.accept(e.id);
            });
            entries.add(e);
        }
        for (ActionSpec a : actions) {
            Entry e = makeEntry(a.id(), a.label(), true, idx++);
            e.active = a.active();
            e.actionRun = a.onClick();
            e.view.setOnClickListener(v -> { if (e.actionRun != null) e.actionRun.run(); });
            entries.add(e);
        }
    }

    private Entry makeEntry(String id, String label, boolean isAction, int index) {
        TextView tv = SessionsListAdapter.tv(getContext(), theme, 13f, false, theme.fgSub);
        tv.setText(label == null ? "" : label);
        tv.setSingleLine(true);
        tv.setClickable(true);
        tv.setFocusable(true);
        tv.setStateListAnimator(null);
        tv.setPadding(theme.dp(11), theme.dp(5), theme.dp(11), theme.dp(5));
        Entry e = new Entry(id == null ? "" : id, isAction, tv);
        tv.setBackground(e.bg);
        row.addView(tv, SessionsListAdapter.llp(WC, WC, index == 0 ? 0 : theme.dp(6), 0, 0, 0));
        return e;
    }

    private void syncActionBindings() {
        int offset = filters.size();
        for (int i = 0; i < actions.size() && offset + i < entries.size(); i++) {
            Entry e = entries.get(offset + i);
            ActionSpec a = actions.get(i);
            e.active = a.active();
            e.actionRun = a.onClick();
        }
    }

    private void syncStyles() {
        if (theme == null) return;
        for (Entry e : entries) {
            boolean on = e.isAction ? e.active : e.id.equals(activeFilterId);
            PageShellKit.FilterChipStrip.styleChipView(e.view, e.bg, theme, on);
        }
    }

    private void scrollActiveIntoView() {
        for (Entry e : entries) {
            if (!e.isAction && e.id.equals(activeFilterId)) {
                post(() -> {
                    int w = getWidth();
                    if (w > 0) smoothScrollTo(Math.max(0, e.view.getLeft() - (w - e.view.getWidth()) / 2), 0);
                });
                break;
            }
        }
    }

    private static List<String> buildLayoutKey(List<FilterSpec> fs, List<ActionSpec> as) {
        List<String> key = new ArrayList<>(fs.size() + as.size());
        for (FilterSpec f : fs) key.add("F:" + f.id() + ":" + f.label());
        for (ActionSpec a : as) key.add("A:" + a.id() + ":" + a.label());
        return List.copyOf(key);
    }

    @Override protected void dispatchDraw(Canvas canvas) {
        int sc = canvas.save();
        canvas.clipRect(getScrollX() + getPaddingLeft(), getScrollY() + getPaddingTop(),
            getScrollX() + getWidth() - getPaddingRight(), getScrollY() + getHeight() - getPaddingBottom());
        super.dispatchDraw(canvas);
        canvas.restoreToCount(sc);
    }
}
