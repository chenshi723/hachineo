package ha.chi.neo.ui.drawer;

import ha.chi.neo.ui.model.DrawerModels;
import ha.chi.neo.ui.model.SessionSummary;

/** 左栏抽屉 RecyclerView 扁平行模型（供 AsyncListDiffer 精确差分，0 notifyDataSetChanged）。 */
sealed interface DrawerRow permits
    DrawerRow.GroupHeader,
    DrawerRow.SessionRow,
    DrawerRow.TrashRow,
    DrawerRow.BookmarkGroup,
    DrawerRow.BookmarkRow,
    DrawerRow.FooterRow {

    String stableId();

    record GroupHeader(
        String key,
        String label,
        int count,
        boolean folded,
        boolean showClearMisc
    ) implements DrawerRow {
        @Override public String stableId() { return "grp:" + key; }
    }

    record SessionRow(
        SessionSummary summary,
        boolean active,
        String statusBadge,
        int badgeTone,
        String snippet,
        int hitCount
    ) implements DrawerRow {
        @Override public String stableId() { return "sess:" + summary.id(); }
    }

    record TrashRow(DrawerModels.TrashItem item) implements DrawerRow {
        @Override public String stableId() { return "trash:" + item.id(); }
    }

    record BookmarkGroup(String sid, String title) implements DrawerRow {
        @Override public String stableId() { return "bmg:" + sid; }
    }

    record BookmarkRow(DrawerModels.BookmarkItem item) implements DrawerRow {
        @Override public String stableId() { return "bm:" + item.id(); }
    }

    record FooterRow(String id, String text, boolean clickableLoadMore) implements DrawerRow {
        @Override public String stableId() { return "foot:" + id; }
    }
}
