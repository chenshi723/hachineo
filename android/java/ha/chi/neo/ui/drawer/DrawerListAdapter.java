package ha.chi.neo.ui.drawer;

import android.content.Context;
import android.graphics.drawable.GradientDrawable;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ImageView;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.recyclerview.widget.AsyncDifferConfig;
import androidx.recyclerview.widget.AsyncListDiffer;
import androidx.recyclerview.widget.DiffUtil;
import androidx.recyclerview.widget.ListUpdateCallback;
import androidx.recyclerview.widget.RecyclerView;

import ha.chi.neo.ui.model.DrawerModels;
import ha.chi.neo.ui.model.SessionSummary;
import ha.chi.neo.ui.theme.NativeTheme;
import ha.chi.neo.ui.theme.UiMotion;

import java.util.List;

/**
 * 左栏抽屉高性能 RecyclerView 适配器（内联顶部 Header + AsyncListDiffer 增量差分，零 NestedScrollView 套娃）。
 */
final class DrawerListAdapter extends RecyclerView.Adapter<RecyclerView.ViewHolder> {
    interface RowListener {
        void onToggleGroup(String groupKey);
        void onClearMiscClicked();
        void onSessionClicked(SessionSummary summary, boolean hasHit);
        void onSessionMenuClicked(SessionSummary summary);
        default void onSessionMenuClicked(View anchor, SessionSummary summary) { onSessionMenuClicked(summary); }
        void onRestoreTrash(String id);
        void onPurgeTrash(String id);
        void onBookmarkClicked(DrawerModels.BookmarkItem item);
        void onDeleteBookmark(String id);
        void onLoadMoreClicked();
    }

    static final class GroupVH extends RecyclerView.ViewHolder {
        final ImageView chevIcon;
        final TextView label, countBadge, clearBtn;
        final GradientDrawable countBadgeBg = new GradientDrawable();
        final GradientDrawable clearBtnBg = new GradientDrawable();
        NativeTheme lastTheme;
        boolean lastPin, lastFolded, lastFoldInit, lastShowClear;

        GroupVH(View r, ImageView chevIcon, TextView label, TextView countBadge, TextView clearBtn) {
            super(r);
            this.chevIcon = chevIcon;
            this.label = label;
            this.countBadge = countBadge;
            this.clearBtn = clearBtn;
            this.countBadge.setBackground(countBadgeBg);
            this.clearBtn.setBackground(clearBtnBg);
        }
    }

    static final class SessionVH extends RecyclerView.ViewHolder {
        final View activeBar, statusDot;
        final ImageView pinIcon, moreBtn;
        final TextView title, snippet, meta, badge;
        final GradientDrawable cardBg = new GradientDrawable();
        final GradientDrawable dotBg = new GradientDrawable();
        NativeTheme lastActiveTheme, lastBindTheme;
        boolean lastActive, lastActiveInit, lastPinned, lastPinActive, lastHasBadge;
        int lastBadgeTone = -1;

        SessionVH(View r, View activeBar, ImageView pinIcon, TextView title, TextView snippet,
                  TextView meta, View statusDot, TextView badge, ImageView moreBtn) {
            super(r);
            this.activeBar = activeBar;
            this.pinIcon = pinIcon;
            this.title = title;
            this.snippet = snippet;
            this.meta = meta;
            this.statusDot = statusDot;
            this.badge = badge;
            this.moreBtn = moreBtn;
            this.dotBg.setShape(GradientDrawable.OVAL);
            this.statusDot.setBackground(dotBg);
            r.setBackground(cardBg);
        }
    }

    static final class TrashVH extends RecyclerView.ViewHolder {
        final TextView title, meta, restoreBtn, purgeBtn;
        final GradientDrawable cardBg = new GradientDrawable();
        final GradientDrawable restoreBg = new GradientDrawable();
        final GradientDrawable purgeBg = new GradientDrawable();
        NativeTheme lastTheme;

        TrashVH(View r, TextView title, TextView meta, TextView restoreBtn, TextView purgeBtn) {
            super(r);
            this.title = title;
            this.meta = meta;
            this.restoreBtn = restoreBtn;
            this.purgeBtn = purgeBtn;
            r.setBackground(cardBg);
            restoreBtn.setBackground(restoreBg);
            purgeBtn.setBackground(purgeBg);
        }
    }

    static final class BookmarkVH extends RecyclerView.ViewHolder {
        final TextView excerpt, sub;
        final ImageView delBtn;
        final GradientDrawable cardBg = new GradientDrawable();
        NativeTheme lastTheme;

        BookmarkVH(View r, TextView excerpt, TextView sub, ImageView delBtn) {
            super(r);
            this.excerpt = excerpt;
            this.sub = sub;
            this.delBtn = delBtn;
            r.setBackground(cardBg);
        }
    }

    static final class TextVH extends RecyclerView.ViewHolder {
        final TextView tv;
        final GradientDrawable footerBg = new GradientDrawable();
        NativeTheme lastTheme;
        boolean lastClickable, lastIsSrHint, lastInit;

        TextVH(TextView tv) { super(tv); this.tv = tv; }
    }

    private static final class HeaderVH extends RecyclerView.ViewHolder {
        HeaderVH(View v) { super(v); }
    }

    private static final int VT_HEADER = 0, VT_GROUP = 1, VT_SESSION = 2, VT_TRASH = 3, VT_BM_GROUP = 4, VT_BM_ROW = 5, VT_FOOTER = 6;
    private static final String PAYLOAD_ACTIVE = "active";

    private static final DiffUtil.ItemCallback<DrawerRow> DIFF = new DiffUtil.ItemCallback<>() {
        @Override public boolean areItemsTheSame(@NonNull DrawerRow a, @NonNull DrawerRow b) { return a.stableId().equals(b.stableId()); }
        @Override public boolean areContentsTheSame(@NonNull DrawerRow a, @NonNull DrawerRow b) { return a.equals(b); }
    };

    private NativeTheme theme;
    private final RowListener listener;
    private final View headerView;
    private final int headerOffset;
    private final DrawerRowBinder rowBinder = new DrawerRowBinder();
    private final AsyncListDiffer<DrawerRow> differ;
    private String activeSid;

    DrawerListAdapter(NativeTheme theme, RowListener listener, View headerView) {
        this.theme = theme;
        this.listener = listener;
        this.headerView = headerView;
        this.headerOffset = headerView != null ? 1 : 0;
        ListUpdateCallback cb = new ListUpdateCallback() {
            @Override public void onInserted(int pos, int count) { notifyItemRangeInserted(pos + headerOffset, count); }
            @Override public void onRemoved(int pos, int count) { notifyItemRangeRemoved(pos + headerOffset, count); }
            @Override public void onMoved(int from, int to) { notifyItemMoved(from + headerOffset, to + headerOffset); }
            @Override public void onChanged(int pos, int count, Object payload) { notifyItemRangeChanged(pos + headerOffset, count, payload); }
        };
        this.differ = new AsyncListDiffer<>(cb, new AsyncDifferConfig.Builder<>(DIFF).build());
    }

    void submitList(List<DrawerRow> rows) {
        differ.submitList(rows == null || rows.isEmpty() ? null : rows);
    }

    void updateTheme(NativeTheme nextTheme) {
        if (nextTheme == null || nextTheme == theme) return;
        this.theme = nextTheme;
        int count = differ.getCurrentList().size();
        if (count > 0) notifyItemRangeChanged(headerOffset, count, "theme");
    }

    void setActiveSessionIdImmediate(String sid) {
        String next = sid == null ? "" : sid;
        if (next.equals(activeSid)) return;
        String prev = activeSid;
        activeSid = next;
        List<DrawerRow> cur = differ.getCurrentList();
        for (int i = 0; i < cur.size(); i++) {
            if (cur.get(i) instanceof DrawerRow.SessionRow sr) {
                String id = sr.summary().id();
                if (id.equals(prev) || id.equals(next) || (sr.active() && !id.equals(next))) {
                    notifyItemChanged(i + headerOffset, PAYLOAD_ACTIVE);
                }
            }
        }
    }

    @Override
    public int getItemCount() {
        return headerOffset + differ.getCurrentList().size();
    }

    @Override
    public int getItemViewType(int position) {
        if (headerOffset > 0 && position == 0) return VT_HEADER;
        DrawerRow row = differ.getCurrentList().get(position - headerOffset);
        if (row instanceof DrawerRow.GroupHeader) return VT_GROUP;
        if (row instanceof DrawerRow.SessionRow) return VT_SESSION;
        if (row instanceof DrawerRow.TrashRow) return VT_TRASH;
        if (row instanceof DrawerRow.BookmarkGroup) return VT_BM_GROUP;
        if (row instanceof DrawerRow.BookmarkRow) return VT_BM_ROW;
        return VT_FOOTER;
    }

    @NonNull
    @Override
    public RecyclerView.ViewHolder onCreateViewHolder(@NonNull ViewGroup parent, int viewType) {
        if (viewType == VT_HEADER) {
            if (headerView.getParent() instanceof ViewGroup vg) vg.removeView(headerView);
            return new HeaderVH(headerView);
        }
        Context c = parent.getContext();
        return switch (viewType) {
            case VT_GROUP -> rowBinder.createGroupHolder(c, theme);
            case VT_SESSION -> rowBinder.createSessionHolder(c, theme);
            case VT_TRASH -> rowBinder.createTrashHolder(c, theme);
            case VT_BM_GROUP -> rowBinder.createBmGroupHolder(c, theme);
            case VT_BM_ROW -> rowBinder.createBmRowHolder(c, theme);
            default -> rowBinder.createFooterHolder(c, theme);
        };
    }

    @Override
    public void onBindViewHolder(@NonNull RecyclerView.ViewHolder holder, int position) {
        if (position < headerOffset) return;
        DrawerRow row = differ.getCurrentList().get(position - headerOffset);
        if (row instanceof DrawerRow.GroupHeader g && holder instanceof GroupVH h) {
            rowBinder.bindGroup(h, g, theme, listener);
        } else if (row instanceof DrawerRow.SessionRow s && holder instanceof SessionVH h) {
            rowBinder.bindSession(h, s, isRowActive(s), theme, listener);
        } else if (row instanceof DrawerRow.TrashRow t && holder instanceof TrashVH h) {
            rowBinder.bindTrash(h, t, theme, listener);
        } else if (row instanceof DrawerRow.BookmarkGroup bg && holder instanceof TextVH h) {
            rowBinder.bindBmGroup(h, bg, theme);
        } else if (row instanceof DrawerRow.BookmarkRow bm && holder instanceof BookmarkVH h) {
            rowBinder.bindBookmark(h, bm, theme, listener);
        } else if (row instanceof DrawerRow.FooterRow f && holder instanceof TextVH h) {
            rowBinder.bindFooter(h, f, theme, listener);
        }
    }

    @Override
    public void onBindViewHolder(@NonNull RecyclerView.ViewHolder holder, int position, @NonNull List<Object> payloads) {
        if (position < headerOffset) return;
        if (payloads.size() == 1 && PAYLOAD_ACTIVE.equals(payloads.get(0))
            && holder instanceof SessionVH h
            && differ.getCurrentList().get(position - headerOffset) instanceof DrawerRow.SessionRow r) {
            rowBinder.applySessionActive(h, isRowActive(r), theme);
            return;
        }
        onBindViewHolder(holder, position);
    }

    @Override
    public void onViewRecycled(@NonNull RecyclerView.ViewHolder holder) {
        if (holder instanceof SessionVH sh) UiMotion.setPulseRunning(sh.statusDot, false);
        super.onViewRecycled(holder);
    }

    private boolean isRowActive(DrawerRow.SessionRow r) {
        return activeSid != null ? r.summary().id().equals(activeSid) : r.active();
    }
}
