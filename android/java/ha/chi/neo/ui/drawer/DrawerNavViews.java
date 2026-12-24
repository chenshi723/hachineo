package ha.chi.neo.ui.drawer;

import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.CheckBox;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import ha.chi.neo.ui.theme.NativeTheme;
import ha.chi.neo.ui.theme.SkinRules;
import ha.chi.neo.ui.theme.ThemeIcons;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.BooleanSupplier;

/**
 * 左栏竖排导航（#side-nav：默认常驻 对话/项目/定时任务 + 「更多」原地展开与原地勾选「自定常驻项…」）。
 * 1:1 对齐主力 13-nav-menus.js；底部账户栏拆入 DrawerAccountFooter。
 */
final class DrawerNavViews {
    static final List<String> ALL_NAV_IDS = List.of(
        "sessions", "projects", "sched", "bookmarks", "ext", "caps", "usage", "help", "changelog"
    );
    static final List<String> DEFAULT_PINS = List.of("sessions", "projects", "sched");

    interface NavActionListener {
        default void onOpenSessions() {}
        void onOpenProjects();
        void onOpenScheduledTasks();
        void onOpenExtensions();
        void onOpenCapabilities();
        void onOpenUsage();
        void onOpenHelp();
        void onOpenChangelog();
        void onCustomizePins();
        default void onNavPinsChanged(List<String> pins) {}
        void onToggleBookmarks();
        void onToggleTrash();
        void onToggleSearchFilter();
    }

    private record NavMeta(String id, String iconName, String zhLabel, Runnable action) {}

    private static final class NavItemHolder {
        final String id, iconName;
        final LinearLayout row;
        final ImageView icon, caret;
        final TextView label;
        final CheckBox check;
        final DrawerChromeDrawable bg = new DrawerChromeDrawable();

        NavItemHolder(String id, String iconName, LinearLayout row,
                      ImageView icon, TextView label, ImageView caret, CheckBox check) {
            this.id = id;
            this.iconName = iconName;
            this.row = row;
            this.icon = icon;
            this.label = label;
            this.caret = caret;
            this.check = check;
        }
    }

    private final Context ctx;
    private NativeTheme theme;
    private final NavActionListener navListener;
    private final BooleanSupplier isSearchExpanded;
    private final Map<String, NavMeta> metas = new LinkedHashMap<>();
    private final List<NavItemHolder> activeRows = new ArrayList<>();
    private final List<String> pinnedIds = new ArrayList<>(DEFAULT_PINS);

    private final LinearLayout navSection, navList, navPinsHost, navSubRow, navSubBox;
    private final DrawerChromeDrawable navSubGuideBg = new DrawerChromeDrawable();
    private final View navDivider;
    private final NavItemHolder moreItem;
    private final DrawerAccountFooter accountFooter;
    private boolean moreExpanded, navEditMode;
    private String activePage = "";
    private SessionDrawerView.Mode lastActiveMode = SessionDrawerView.Mode.SESSIONS;

    DrawerNavViews(
        Context ctx, NativeTheme theme, String brandTitle,
        NavActionListener navListener, BooleanSupplier isSearchExpanded, Runnable onOpenAppearance
    ) {
        this.ctx = ctx;
        this.theme = theme;
        this.navListener = navListener;
        this.isSearchExpanded = isSearchExpanded;
        registerMetas();

        navSection = new LinearLayout(ctx);
        navSection.setOrientation(LinearLayout.VERTICAL);

        navList = new LinearLayout(ctx);
        navList.setOrientation(LinearLayout.VERTICAL);
        navSection.addView(navList, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        navPinsHost = new LinearLayout(ctx);
        navPinsHost.setOrientation(LinearLayout.VERTICAL);
        navList.addView(navPinsHost, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        moreItem = makeNavItem("more", "ic_more_horiz", NativeTheme.t("更多"), true, false, this::toggleMoreAccordion);
        navList.addView(moreItem.row, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        navSubRow = new LinearLayout(ctx);
        navSubRow.setOrientation(LinearLayout.HORIZONTAL);
        navSubRow.setVisibility(View.GONE);
        LinearLayout.LayoutParams srlp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        srlp.setMarginStart(theme.dp(20));
        srlp.topMargin = theme.dp(2);
        srlp.bottomMargin = theme.dp(2);
        navList.addView(navSubRow, srlp);

        navSubBox = new LinearLayout(ctx);
        navSubBox.setOrientation(LinearLayout.VERTICAL);
        navSubBox.setBackground(navSubGuideBg);
        navSubBox.setPaddingRelative(theme.dp(10), 0, 0, 0);
        navSubRow.addView(navSubBox, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        // Web style.css .side-nav { border-bottom: 0; margin-bottom: 0 }
        navDivider = new View(ctx);
        navDivider.setVisibility(View.GONE);
        navSection.addView(navDivider, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0));

        accountFooter = new DrawerAccountFooter(ctx, theme, brandTitle, onOpenAppearance);
        rebuildNavRows();
    }

    private void registerMetas() {
        metas.put("sessions", new NavMeta("sessions", "ic_sessions", "对话",
            () -> { if (navListener != null) navListener.onOpenSessions(); }));
        metas.put("projects", new NavMeta("projects", "ic_folder", "项目",
            () -> { if (navListener != null) navListener.onOpenProjects(); }));
        metas.put("sched", new NavMeta("sched", "ic_stopwatch", "定时任务",
            () -> { if (navListener != null) navListener.onOpenScheduledTasks(); }));
        metas.put("bookmarks", new NavMeta("bookmarks", "ic_bookmark", "书签",
            () -> { if (navListener != null) navListener.onToggleBookmarks(); }));
        metas.put("ext", new NavMeta("ext", "ic_puzzle", "扩展",
            () -> { if (navListener != null) navListener.onOpenExtensions(); }));
        metas.put("caps", new NavMeta("caps", "ic_bolt", "能力",
            () -> { if (navListener != null) navListener.onOpenCapabilities(); }));
        metas.put("usage", new NavMeta("usage", "ic_usage", "用量",
            () -> { if (navListener != null) navListener.onOpenUsage(); }));
        metas.put("help", new NavMeta("help", "ic_help", "帮助",
            () -> { if (navListener != null) navListener.onOpenHelp(); }));
        metas.put("changelog", new NavMeta("changelog", "ic_changelog", "更新日志",
            () -> { if (navListener != null) navListener.onOpenChangelog(); }));
    }

    View navView() { return navSection; }
    View accountView() { return accountFooter.view(); }
    void dismissAccountActions() { accountFooter.dismissPopover(); }
    void setAccountActions(List<DrawerAccountPopover.Action> actions) { accountFooter.setActions(actions); }
    void setAccountInfo(String subtitle) { accountFooter.setSubtitle(subtitle); }
    void setAccountProfile(String displayName, String avatarDataUrl) { accountFooter.setProfile(displayName, avatarDataUrl); }
    void setSettingsOpen(boolean open) { accountFooter.setSettingsOpen(open); }

    void setActivePage(String pageId) {
        String next = pageId == null ? "" : pageId;
        if (next.equals(activePage)) return;
        activePage = next;
        syncActiveMode(lastActiveMode);
    }

    void setNavPins(List<String> pins) {
        List<String> normalized = normalizePins(pins);
        if (normalized.equals(pinnedIds)) return;
        pinnedIds.clear();
        pinnedIds.addAll(normalized);
        rebuildNavRows();
        syncActiveMode(lastActiveMode);
    }

    void enterPinEditMode() {
        moreExpanded = true;
        navEditMode = true;
        navSubRow.setVisibility(View.VISIBLE);
        navSubRow.setAlpha(1f);
        navSubRow.setTranslationY(0f);
        rebuildNavRows();
        syncActiveMode(lastActiveMode);
    }

    void exitPinEditMode() {
        if (!navEditMode) return;
        navEditMode = false;
        rebuildNavRows();
        syncActiveMode(lastActiveMode);
    }

    private static List<String> normalizePins(List<String> raw) {
        if (raw == null) return new ArrayList<>(DEFAULT_PINS);
        Set<String> set = new LinkedHashSet<>();
        for (String id : ALL_NAV_IDS) if (raw.contains(id)) set.add(id);
        return new ArrayList<>(set);
    }

    private void rebuildNavRows() {
        navPinsHost.removeAllViews();
        navSubBox.removeAllViews();
        activeRows.clear();

        Set<String> pinSet = new LinkedHashSet<>(pinnedIds);
        for (String id : ALL_NAV_IDS) {
            if (!pinSet.contains(id)) continue;
            NavMeta m = metas.get(id);
            if (m == null) continue;
            NavItemHolder h = makeNavItem(m.id(), m.iconName(), NativeTheme.t(m.zhLabel()), false, false, m.action());
            activeRows.add(h);
            navPinsHost.addView(h.row, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        }

        if (navEditMode) {
            for (String id : ALL_NAV_IDS) {
                NavMeta m = metas.get(id);
                if (m == null) continue;
                NavItemHolder h = makeNavItem(m.id(), m.iconName(), NativeTheme.t(m.zhLabel()), false, true, null);
                h.check.setChecked(pinSet.contains(id));
                h.row.setOnClickListener(v -> h.check.toggle());
                h.check.setOnCheckedChangeListener((btn, checked) -> onPinToggled(id, checked));
                activeRows.add(h);
                navSubBox.addView(h.row, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
            }
            NavItemHolder done = makeNavItem("done", "", NativeTheme.t("完成"), false, false, this::exitPinEditMode);
            styleSubRowSpacing(done, true);
            activeRows.add(done);
            navSubBox.addView(done.row, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        } else {
            for (String id : ALL_NAV_IDS) {
                if (pinSet.contains(id)) continue;
                NavMeta m = metas.get(id);
                if (m == null) continue;
                NavItemHolder h = makeNavItem(m.id(), m.iconName(), NativeTheme.t(m.zhLabel()), false, false, m.action());
                styleSubRowSpacing(h, false);
                activeRows.add(h);
                navSubBox.addView(h.row, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
            }
            NavItemHolder cust = makeNavItem("customize", "", NativeTheme.t("自定常驻项…"), false, false, () -> {
                navEditMode = true;
                rebuildNavRows();
                syncActiveMode(lastActiveMode);
                if (navListener != null) navListener.onCustomizePins();
            });
            styleSubRowSpacing(cust, true);
            activeRows.add(cust);
            navSubBox.addView(cust.row, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        }
    }

    private void onPinToggled(String id, boolean checked) {
        List<String> next = new ArrayList<>();
        for (String k : ALL_NAV_IDS) {
            if (k.equals(id)) {
                if (checked) next.add(k);
            } else if (pinnedIds.contains(k)) {
                next.add(k);
            }
        }
        pinnedIds.clear();
        pinnedIds.addAll(next);
        rebuildNavRows();
        syncActiveMode(lastActiveMode);
        if (navListener != null) navListener.onNavPinsChanged(List.copyOf(pinnedIds));
    }

    private void styleSubRowSpacing(NavItemHolder sub, boolean plain) {
        sub.row.setMinimumHeight(theme.dp(plain ? 30 : 40));
        sub.row.setPadding(theme.dp(12), theme.dp(plain ? 5 : 8), theme.dp(12), theme.dp(plain ? 5 : 8));
    }

    void applyNavInsets(int insetL, int insetR) {
        int hPad = theme.dp(8);
        navList.setPadding(hPad + insetL, 0, hPad + insetR, 0);
    }

    void applyAccountInsets(int insetL, int insetR, int insetB) {
        accountFooter.applyInsets(insetL, insetR, insetB);
    }

    void setAccountImeTranslationY(float ty) {
        accountFooter.setImeTranslationY(ty);
    }

    void applyTheme(NativeTheme nextTheme, SessionDrawerView.Mode activeMode) {
        if (nextTheme == null) return;
        this.theme = nextTheme;
        int divCol = theme.tokens.rules.navDividerColor(theme.tokens);
        navDivider.setVisibility(View.GONE);
        navSubGuideBg.setStyle(Color.TRANSPARENT, 0f, 0, Color.TRANSPARENT, theme.borderPx(1f), divCol);
        accountFooter.applyTheme(theme);
        syncActiveMode(activeMode);
    }

    void syncActiveMode(SessionDrawerView.Mode activeMode) {
        this.lastActiveMode = activeMode != null ? activeMode : SessionDrawerView.Mode.SESSIONS;
        SkinRules rules = theme.tokens.rules;
        SkinRules.DrawerStyle ds = rules.drawerStyle();
        float radius = theme.dpF(ds.navActiveCornerDp());

        styleNavHolder(moreItem, false, rules, radius);
        for (NavItemHolder item : activeRows) {
            boolean active = !navEditMode && !activePage.isEmpty() && activePage.equals(item.id);
            if (!navEditMode && !active && this.lastActiveMode == SessionDrawerView.Mode.BOOKMARKS && "bookmarks".equals(item.id)) active = true;
            styleNavHolder(item, active, rules, radius);
        }
    }

    private void styleNavHolder(NavItemHolder item, boolean active, SkinRules rules, float radius) {
        int fill = rules.navActiveFill(theme.tokens, active);
        int fgCol = rules.navItemTextColor(theme.tokens, active);
        boolean plainLink = item.iconName == null || item.iconName.isEmpty();
        item.bg.setStyle(fill, radius, 0, Color.TRANSPARENT, 0, theme.accent);
        item.label.setTextColor(plainLink ? theme.tokens.fg3Decor : fgCol);
        item.label.setTextSize(TypedValue.COMPLEX_UNIT_SP, theme.uiSp(plainLink ? 12.5f : 15f));
        item.label.setTypeface(active ? theme.uiBoldTypeface : theme.uiTypeface);
        if (plainLink) {
            item.icon.setVisibility(View.GONE);
        } else {
            item.icon.setVisibility(View.VISIBLE);
            ThemeIcons.applyTo(item.icon, item.iconName, fgCol);
        }
        if (item.caret != null) {
            ThemeIcons.applyTo(item.caret, "ic_chev_down", theme.fgMuted);
            item.caret.setRotation(moreExpanded ? 180f : 0f);
        }
        if (item.check != null) item.check.setButtonTintList(ColorStateList.valueOf(theme.accent));
    }

    private NavItemHolder makeNavItem(String id, String iconName, String labelText,
                                      boolean showCaret, boolean showCheck, Runnable onClick) {
        LinearLayout row = new LinearLayout(ctx);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setMinimumHeight(theme.dp(40));
        row.setPadding(theme.dp(12), theme.dp(8), theme.dp(12), theme.dp(8));
        row.setClickable(true);
        row.setFocusable(true);
        row.setStateListAnimator(null);
        if (onClick != null) row.setOnClickListener(v -> onClick.run());

        ImageView iv = new ImageView(ctx);
        iv.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
        LinearLayout.LayoutParams ilp = new LinearLayout.LayoutParams(theme.dp(18), theme.dp(18));
        ilp.rightMargin = theme.dp(12);
        row.addView(iv, ilp);

        TextView tv = new TextView(ctx);
        tv.setText(labelText);
        tv.setSingleLine(true);
        tv.setEllipsize(TextUtils.TruncateAt.END);
        tv.setIncludeFontPadding(false);
        row.addView(tv, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        ImageView caret = null;
        if (showCaret) {
            caret = new ImageView(ctx);
            caret.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
            LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(theme.dp(15), theme.dp(15));
            clp.leftMargin = theme.dp(6);
            row.addView(caret, clp);
        }
        CheckBox cb = null;
        if (showCheck) {
            cb = new CheckBox(ctx);
            cb.setButtonTintList(ColorStateList.valueOf(theme.accent));
            row.addView(cb, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        }
        NavItemHolder holder = new NavItemHolder(id, iconName, row, iv, tv, caret, cb);
        row.setBackground(holder.bg);
        return holder;
    }

    private void toggleMoreAccordion() {
        moreExpanded = !moreExpanded;
        if (!moreExpanded && navEditMode) {
            navEditMode = false;
            rebuildNavRows();
            syncActiveMode(lastActiveMode);
        }
        navSubRow.setVisibility(moreExpanded ? View.VISIBLE : View.GONE);
        navSubRow.setAlpha(1f);
        navSubRow.setTranslationY(0f);
        if (moreItem.caret != null) {
            ThemeIcons.applyTo(moreItem.caret, "ic_chev_down", theme.fgMuted);
            moreItem.caret.setRotation(moreExpanded ? 180f : 0f);
        }
    }
}
