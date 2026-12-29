package ha.chi.neo.ui.pages;

import android.content.Context;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import ha.chi.neo.ui.model.DrawerModels;
import ha.chi.neo.ui.model.SessionSummary;
import ha.chi.neo.ui.net.NativeDrawerClient;
import ha.chi.neo.ui.theme.NativeTheme;
import ha.chi.neo.ui.theme.SkinPageMetrics;
import ha.chi.neo.ui.theme.ThemeIcons;
import ha.chi.neo.ui.theme.UiCopy;
import ha.chi.neo.ui.widgets.PageShellKit;

import java.text.DateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/** 书签页批量选择条、导出完成横幅、复选框样式与纯逻辑辅助（从 BookmarksPageView 拆分，保持单文件 <= 450 行）。 */
final class BookmarksPageHelper {
    static final int MP = ViewGroup.LayoutParams.MATCH_PARENT;
    static final int WC = ViewGroup.LayoutParams.WRAP_CONTENT;

    enum Mode { LIST, SELECT, EXPORTED }

    interface ChromeActions {
        void onToggleSelectMode();
        void onToggleSelectAll();
        void onExportSelected();
        void onDeleteSelected();
        void onSaveExported();
        void onShareExported();
        void onOpenExportedDir();
        void onDismissExported();
    }

    private BookmarksPageHelper() {}

    static List<BookmarksPageView.BmRow> buildRows(
        boolean loaded, boolean unreadable, String loadError,
        List<DrawerModels.BookmarkItem> items, List<SessionSummary> cachedList, Set<String> deletingIds,
        boolean selectMode, Set<String> selectedIds
    ) {
        List<BookmarksPageView.BmRow> rows = new ArrayList<>();
        if (unreadable) rows.add(new BookmarksPageView.BannerRow(NativeTheme.t("部分会话目录暂时无法读取，相关书签已保留。")));
        if (!loaded) {
            rows.add(loadError != null && !loadError.isEmpty()
                ? new BookmarksPageView.EmptyRow(true, NativeTheme.f("书签读取失败：{0}", loadError))
                : new BookmarksPageView.EmptyRow(false, UiCopy.reading()));
            return rows;
        }
        if (items == null || items.isEmpty()) {
            rows.add(new BookmarksPageView.EmptyRow(false, NativeTheme.t("暂无书签。点击消息下方的书签图标即可添加。")));
            return rows;
        }
        Map<String, String> cachedTitles = new HashMap<>();
        if (cachedList != null) {
            for (SessionSummary s : cachedList) {
                if (s != null && !s.id().isEmpty() && !s.title().isEmpty() && !"(无标题)".equals(s.title())) cachedTitles.put(s.id(), s.title());
            }
        }
        Map<String, List<DrawerModels.BookmarkItem>> groups = new LinkedHashMap<>();
        for (DrawerModels.BookmarkItem b : items) groups.computeIfAbsent(b.sid(), k -> new ArrayList<>()).add(b);
        boolean firstGroup = true;
        for (Map.Entry<String, List<DrawerModels.BookmarkItem>> e : groups.entrySet()) {
            String sid = e.getKey(), cached = cachedTitles.get(sid);
            List<DrawerModels.BookmarkItem> list = e.getValue();
            String fb = list.isEmpty() ? "" : list.get(0).title();
            boolean missingTitle = (cached == null || cached.isEmpty()) && (fb == null || fb.isEmpty());
            String title = cached != null && !cached.isEmpty() ? cached
                : (fb != null && !fb.isEmpty() ? fb : NativeTheme.t("（无标题）"));
            boolean grpAll = false;
            if (selectMode && selectedIds != null) {
                int selectable = 0;
                grpAll = true;
                for (DrawerModels.BookmarkItem b : list) {
                    if (deletingIds != null && deletingIds.contains(b.id())) continue;
                    selectable++;
                    if (!selectedIds.contains(b.id())) { grpAll = false; break; }
                }
                if (selectable == 0) grpAll = false;
            }
            rows.add(new BookmarksPageView.GroupRow(sid, title, list.size(), unreadable && missingTitle, firstGroup, selectMode, grpAll));
            firstGroup = false;
            for (int i = 0; i < list.size(); i++) {
                DrawerModels.BookmarkItem b = list.get(i);
                boolean del = deletingIds != null && deletingIds.contains(b.id());
                boolean sel = selectMode && !del && selectedIds != null && selectedIds.contains(b.id());
                rows.add(new BookmarksPageView.ItemRow(b, del, i == list.size() - 1, selectMode, sel));
            }
        }
        return rows;
    }

    static List<String> allIds(List<DrawerModels.BookmarkItem> items) { return allIds(items, Set.of()); }

    static List<String> allIds(List<DrawerModels.BookmarkItem> items, Set<String> excludeIds) {
        if (items == null || items.isEmpty()) return List.of();
        List<String> out = new ArrayList<>(items.size());
        for (DrawerModels.BookmarkItem b : items) {
            if (b != null && !b.id().isEmpty() && (excludeIds == null || !excludeIds.contains(b.id()))) out.add(b.id());
        }
        return List.copyOf(out);
    }

    static boolean canAcceptSingleDelete(
        boolean destroyed, boolean selectMode, boolean batchDeleting, boolean exporting,
        String itemId, List<DrawerModels.BookmarkItem> currentItems, Set<String> deletingIds
    ) {
        if (destroyed || selectMode || batchDeleting || exporting || itemId == null || itemId.isEmpty()) return false;
        if (deletingIds != null && deletingIds.contains(itemId)) return false;
        if (currentItems == null || currentItems.isEmpty()) return false;
        for (DrawerModels.BookmarkItem b : currentItems) {
            if (b != null && itemId.equals(b.id())) return true;
        }
        return false;
    }

    static List<String> filterLiveIds(
        List<String> rawTargets, List<DrawerModels.BookmarkItem> items, Set<String> deletingIds
    ) {
        Set<String> liveIds = new LinkedHashSet<>(allIds(items, deletingIds));
        List<String> targets = new ArrayList<>(rawTargets.size());
        for (String id : rawTargets) if (liveIds.contains(id)) targets.add(id);
        return targets;
    }

    static List<DrawerModels.BookmarkItem> withoutIds(List<DrawerModels.BookmarkItem> items, Set<String> gone) {
        List<DrawerModels.BookmarkItem> next = new ArrayList<>(items.size());
        for (DrawerModels.BookmarkItem b : items) if (!gone.contains(b.id())) next.add(b);
        return List.copyOf(next);
    }

    static Set<String> pruneSelection(Set<String> selectedIds, List<DrawerModels.BookmarkItem> items) {
        if (selectedIds == null || selectedIds.isEmpty() || items == null || items.isEmpty()) return new LinkedHashSet<>();
        Set<String> valid = new LinkedHashSet<>(items.size());
        for (DrawerModels.BookmarkItem b : items) if (b != null && !b.id().isEmpty()) valid.add(b.id());
        Set<String> kept = new LinkedHashSet<>();
        for (String id : selectedIds) if (valid.contains(id)) kept.add(id);
        return kept;
    }

    static boolean toggleGroupSelection(Set<String> selectedIds, List<DrawerModels.BookmarkItem> items, String sid) {
        return toggleGroupSelection(selectedIds, items, Set.of(), sid);
    }

    static boolean toggleGroupSelection(
        Set<String> selectedIds, List<DrawerModels.BookmarkItem> items, Set<String> excludeIds, String sid
    ) {
        if (selectedIds == null || items == null || sid == null || sid.isEmpty()) return false;
        List<String> groupIds = new ArrayList<>();
        for (DrawerModels.BookmarkItem b : items) {
            if (b != null && sid.equals(b.sid()) && !b.id().isEmpty()
                    && (excludeIds == null || !excludeIds.contains(b.id()))) {
                groupIds.add(b.id());
            }
        }
        if (groupIds.isEmpty()) return false;
        boolean allChecked = selectedIds.containsAll(groupIds);
        if (allChecked) selectedIds.removeAll(groupIds);
        else selectedIds.addAll(groupIds);
        return true;
    }

    static String baseNameOf(String path) {
        if (path == null || path.isEmpty()) return "";
        int i = path.lastIndexOf('/');
        return i >= 0 && i + 1 < path.length() ? path.substring(i + 1) : path;
    }

    static String parentDirOf(String path) {
        if (path == null || path.isEmpty()) return "";
        int i = path.lastIndexOf('/');
        return i > 0 ? path.substring(0, i) : "";
    }

    /** 构造书签导出完成横幅文案：单条降级为摘录或单条过长截断时明确告知数量，避免伪装完全成功（R2-M05）。 */
    static String formatExportSummary(NativeDrawerClient.ExportResult exported) {
        if (exported == null) return "";
        int count = exported.count();
        int excerptOnly = Math.max(0, exported.excerptOnlyCount());
        int truncated = Math.max(0, exported.truncatedItems());
        String base;
        if (excerptOnly > 0 && truncated > 0) {
            base = NativeTheme.f("已导出 {0} 个书签（其中 {1} 个仅含摘录，{2} 个过长已截断）", count, excerptOnly, truncated);
        } else if (excerptOnly > 0) {
            base = NativeTheme.f("已导出 {0} 个书签（其中 {1} 个仅含摘录）", count, excerptOnly);
        } else if (truncated > 0) {
            base = NativeTheme.f("已导出 {0} 个书签（其中 {1} 个过长已截断）", count, truncated);
        } else {
            base = NativeTheme.f("已导出 {0} 个书签", count);
        }
        String name = baseNameOf(exported.file());
        return name.isEmpty() ? base : (base + " · " + name);
    }

    static String formatRelTime(long ms) {
        if (ms <= 0L) return "";
        long d = Math.max(0L, System.currentTimeMillis() - ms);
        if (d < 60_000L) return NativeTheme.t("刚刚");
        if (d < 3_600_000L) return NativeTheme.f("{0} 分钟前", d / 60_000L);
        if (d < 86_400_000L) return NativeTheme.f("{0} 小时前", d / 3_600_000L);
        if (d < 2_592_000_000L) return NativeTheme.f("{0} 天前", d / 86_400_000L);
        return DateFormat.getDateInstance(DateFormat.SHORT, Locale.getDefault()).format(new Date(ms));
    }

    static TextView makeTv(Context c, NativeTheme t, float sp, boolean bold, int col, int maxLines) {
        TextView tv = new TextView(c);
        tv.setIncludeFontPadding(false);
        styleTv(tv, t, sp, bold, col);
        if (maxLines > 0) {
            tv.setMaxLines(maxLines);
            tv.setEllipsize(TextUtils.TruncateAt.END);
        }
        return tv;
    }

    static void styleTv(TextView tv, NativeTheme t, float sp, boolean bold, int col) {
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, t.uiSp(sp));
        tv.setTypeface(bold ? t.uiBoldTypeface : t.uiTypeface);
        tv.setTextColor(col);
    }

    static LinearLayout.LayoutParams llp(int w, int h, int ms, int mt, int me, int mb) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(w, h);
        lp.setMarginStart(ms);
        lp.topMargin = mt;
        lp.setMarginEnd(me);
        lp.bottomMargin = mb;
        return lp;
    }

    static final class CheckBoxWidget {
        final FrameLayout box;
        final ImageView icon;
        final GradientDrawable bg = new GradientDrawable();

        CheckBoxWidget(Context c, NativeTheme t) {
            box = new FrameLayout(c);
            box.setBackground(bg);
            box.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS);
            icon = new ImageView(c);
            icon.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
            box.addView(icon, new FrameLayout.LayoutParams(t.dp(13), t.dp(13), Gravity.CENTER));
        }

        void bind(NativeTheme t, boolean visible, boolean checked) {
            if (!visible) {
                box.setVisibility(View.GONE);
                return;
            }
            box.setVisibility(View.VISIBLE);
            bg.setColor(checked ? t.tokens.accentBtn : Color.TRANSPARENT);
            bg.setCornerRadius(t.dpF(5f));
            bg.setStroke(t.borderPx(1.5f), checked ? t.tokens.accentBtn : t.tokens.border);
            icon.setVisibility(checked ? View.VISIBLE : View.GONE);
            if (checked) ThemeIcons.applyTo(icon, "ic_check", t.tokens.onAccent);
        }
    }

    /** 书签页顶部操作条（常规态「选择」入口 + 多选操作卡 + 导出完成卡，视觉对齐 SessionsPageView）。 */
    static final class ChromeBar {
        final LinearLayout root;
        private final LinearLayout listRow;
        private final TextView selectEntryBtn;
        private final LinearLayout modeBar;
        private final GradientDrawable modeBarBg = new GradientDrawable();
        private final TextView[] mb = new TextView[5];
        private final ChromeActions actions;
        private String modeBarKey = "";

        ChromeBar(Context ctx, NativeTheme theme, ChromeActions actions) {
            this.actions = actions;
            root = new LinearLayout(ctx);
            root.setOrientation(LinearLayout.VERTICAL);

            listRow = new LinearLayout(ctx);
            listRow.setOrientation(LinearLayout.HORIZONTAL);
            listRow.setGravity(Gravity.END | Gravity.CENTER_VERTICAL);
            selectEntryBtn = PageShellKit.StyledButton.makeButton(
                ctx, theme, NativeTheme.t("选择"), "ghost", true, actions::onToggleSelectMode);
            listRow.addView(selectEntryBtn, new LinearLayout.LayoutParams(WC, WC));
            root.addView(listRow, llp(MP, WC, 0, 0, 0, theme.dp(SkinPageMetrics.G2_DP)));

            modeBar = new LinearLayout(ctx);
            modeBar.setOrientation(LinearLayout.VERTICAL);
            modeBar.setVisibility(View.GONE);
            root.addView(modeBar, llp(MP, WC, 0, 0, 0, theme.dp(SkinPageMetrics.G2_DP)));
        }

        void render(
            NativeTheme theme, Mode mode, boolean loaded, int totalCount, int selectedCount,
            boolean allSelected, boolean busyExport, boolean busyDelete, NativeDrawerClient.ExportResult exported
        ) {
            boolean showListAction = mode == Mode.LIST && loaded && totalCount > 0;
            listRow.setVisibility(showListAction ? View.VISIBLE : View.GONE);
            if (showListAction) {
                selectEntryBtn.setText(NativeTheme.t("选择"));
                PageShellKit.StyledButton.styleButton(selectEntryBtn, theme, "ghost", true);
            }

            if (mode == Mode.LIST || (mode == Mode.EXPORTED && exported == null)) {
                modeBar.setVisibility(View.GONE);
                root.setVisibility(showListAction ? View.VISIBLE : View.GONE);
                return;
            }
            root.setVisibility(View.VISIBLE);
            modeBar.setVisibility(View.VISIBLE);
            PageShellKit.applyCardChrome(modeBar, theme, modeBarBg, 12, 10);

            String f = mode == Mode.EXPORTED ? exported.file() : "";
            boolean hasFile = !f.isEmpty();
            boolean canOpen = hasFile && exported.shared() && !parentDirOf(f).isEmpty();
            String key = mode == Mode.SELECT ? "S" : ("E:" + hasFile + ":" + canOpen);
            if (!key.equals(modeBarKey)) rebuildModeBar(theme, mode, key, hasFile, canOpen);
            syncModeBar(theme, mode, selectedCount, allSelected, busyExport, busyDelete, exported);
        }

        private void rebuildModeBar(NativeTheme theme, Mode mode, String key, boolean hasFile, boolean canOpen) {
            Context ctx = root.getContext();
            modeBarKey = key;
            modeBar.removeAllViews();
            for (int i = 0; i < mb.length; i++) mb[i] = null;
            if (mode == Mode.EXPORTED) {
                mb[0] = makeTv(ctx, theme, 13f, false, theme.fg, 3);
                modeBar.addView(mb[0], llp(MP, WC, 0, 0, 0, theme.dp(8)));
            }
            HorizontalScrollView hsv = new HorizontalScrollView(ctx);
            hsv.setHorizontalScrollBarEnabled(false);
            hsv.setOverScrollMode(View.OVER_SCROLL_NEVER);
            LinearLayout row = new LinearLayout(ctx);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setBaselineAligned(false);
            hsv.addView(row, new FrameLayout.LayoutParams(WC, WC));
            if (mode == Mode.SELECT) {
                mb[0] = addModeBtn(ctx, theme, row, "ghost", actions::onToggleSelectAll);
                mb[1] = makeTv(ctx, theme, 13f, false, theme.fgSub, 1);
                row.addView(mb[1], llp(WC, WC, theme.dp(8), 0, theme.dp(8), 0));
                mb[2] = addModeBtn(ctx, theme, row, "primary", actions::onExportSelected);
                mb[3] = addModeBtn(ctx, theme, row, "danger", actions::onDeleteSelected);
                mb[4] = addModeBtn(ctx, theme, row, "ghost", actions::onToggleSelectMode);
            } else if (mode == Mode.EXPORTED) {
                if (hasFile) {
                    mb[1] = addModeBtn(ctx, theme, row, "primary", actions::onSaveExported);
                    mb[2] = addModeBtn(ctx, theme, row, "ghost", actions::onShareExported);
                    if (canOpen) mb[3] = addModeBtn(ctx, theme, row, "ghost", actions::onOpenExportedDir);
                }
                mb[4] = addModeBtn(ctx, theme, row, "subtle", actions::onDismissExported);
            }
            modeBar.addView(hsv, new LinearLayout.LayoutParams(MP, WC));
        }

        private void syncModeBar(
            NativeTheme theme, Mode mode, int selectedCount, boolean allSelected,
            boolean busyExport, boolean busyDelete, NativeDrawerClient.ExportResult exported
        ) {
            if (mode == Mode.SELECT && mb[0] != null) {
                boolean busy = busyExport || busyDelete;
                styleModeBtn(mb[0], theme, allSelected ? NativeTheme.t("全不选") : NativeTheme.t("全选"), "ghost", !busy);
                styleTv(mb[1], theme, 13f, false, theme.fgSub);
                mb[1].setText(NativeTheme.f("已选 {0} 个", selectedCount));
                boolean canAct = selectedCount > 0 && !busy;
                styleModeBtn(mb[2], theme, NativeTheme.t("导出所选"), "primary", canAct);
                styleModeBtn(mb[3], theme, NativeTheme.t("删除所选"), "danger", canAct);
                styleModeBtn(mb[4], theme, NativeTheme.t("取消选择"), "ghost", !busy);
            } else if (mode == Mode.EXPORTED && exported != null && mb[0] != null) {
                styleTv(mb[0], theme, 13f, false, theme.fg);
                mb[0].setText(formatExportSummary(exported));
                styleModeBtn(mb[1], theme, NativeTheme.t("保存到…"), "primary", true);
                styleModeBtn(mb[2], theme, NativeTheme.t("分享…"), "ghost", true);
                styleModeBtn(mb[3], theme, NativeTheme.t("在文件浏览器打开"), "ghost", true);
                styleModeBtn(mb[4], theme, UiCopy.done(), "subtle", true);
            }
        }

        private static TextView addModeBtn(Context ctx, NativeTheme theme, LinearLayout row, String variant, Runnable onClick) {
            TextView b = PageShellKit.StyledButton.makeButton(ctx, theme, "", variant, true, onClick);
            row.addView(b, llp(WC, WC, row.getChildCount() > 0 ? theme.dp(6) : 0, 0, 0, 0));
            return b;
        }

        private static void styleModeBtn(TextView btn, NativeTheme theme, String label, String variant, boolean enabled) {
            if (btn == null) return;
            btn.setText(label);
            btn.setEnabled(enabled);
            btn.setAlpha(enabled ? 1f : 0.45f);
            PageShellKit.StyledButton.styleButton(btn, theme, variant, true);
        }
    }
}
