package ha.chi.neo.ui.drawer;

import android.content.Context;
import android.graphics.Color;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import ha.chi.neo.ui.theme.NativeTheme;
import ha.chi.neo.ui.theme.SkinRules;
import ha.chi.neo.ui.theme.ThemeIcons;
import ha.chi.neo.ui.theme.UiCopy;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 左栏竖排导航（固定平铺 对话 / 项目 / 书签 / 扩展 / 用量 5 项，去掉空壳「更多」折叠）。
 * 底部账户栏拆入 DrawerAccountFooter。
 */
final class DrawerNavViews {
    static final List<String> ALL_NAV_IDS = List.of(
        "sessions", "projects", "bookmarks", "ext", "usage"
    );

    interface NavActionListener {
        default void onOpenSessions() {}
        void onOpenProjects();
        void onOpenExtensions();
        void onOpenUsage();
        void onToggleBookmarks();
        void onToggleTrash();
        void onToggleSearchFilter();
    }

    private record NavMeta(String id, String iconName, Runnable action) {}

    private static final class NavItemHolder {
        final String id, iconName;
        final LinearLayout row;
        final ImageView icon;
        final TextView label;
        final DrawerChromeDrawable bg = new DrawerChromeDrawable();

        NavItemHolder(String id, String iconName,
                      LinearLayout row, ImageView icon, TextView label) {
            this.id = id;
            this.iconName = iconName;
            this.row = row;
            this.icon = icon;
            this.label = label;
        }
    }

    private final Context ctx;
    private NativeTheme theme;
    private final NavActionListener navListener;
    private final Map<String, NavMeta> metas = new LinkedHashMap<>();
    private final List<NavItemHolder> activeRows = new ArrayList<>();

    private final LinearLayout navSection, navList;
    private final DrawerAccountFooter accountFooter;
    private String activePage = "";
    private SessionDrawerView.Mode lastActiveMode = SessionDrawerView.Mode.SESSIONS;

    DrawerNavViews(
        Context ctx, NativeTheme theme, String brandTitle,
        NavActionListener navListener, Runnable onOpenAppearance
    ) {
        this.ctx = ctx;
        this.theme = theme;
        this.navListener = navListener;
        registerMetas();

        navSection = new LinearLayout(ctx);
        navSection.setOrientation(LinearLayout.VERTICAL);

        navList = new LinearLayout(ctx);
        navList.setOrientation(LinearLayout.VERTICAL);
        navSection.addView(navList, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        accountFooter = new DrawerAccountFooter(ctx, theme, brandTitle, onOpenAppearance);
        buildNavRows();
    }

    private void registerMetas() {
        metas.put("sessions", new NavMeta("sessions", "ic_sessions",
            () -> { if (navListener != null) navListener.onOpenSessions(); }));
        metas.put("projects", new NavMeta("projects", "ic_folder",
            () -> { if (navListener != null) navListener.onOpenProjects(); }));
        metas.put("bookmarks", new NavMeta("bookmarks", "ic_bookmark",
            () -> { if (navListener != null) navListener.onToggleBookmarks(); }));
        metas.put("ext", new NavMeta("ext", "ic_puzzle",
            () -> { if (navListener != null) navListener.onOpenExtensions(); }));
        metas.put("usage", new NavMeta("usage", "ic_usage",
            () -> { if (navListener != null) navListener.onOpenUsage(); }));
    }

    View navView() { return navSection; }
    View accountView() { return accountFooter.view(); }
    void dismissAccountActions() { accountFooter.dismissPopover(); }
    void destroy() { accountFooter.destroy(); }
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

    private void buildNavRows() {
        navList.removeAllViews();
        activeRows.clear();
        for (String id : ALL_NAV_IDS) {
            NavMeta m = metas.get(id);
            if (m == null) continue;
            NavItemHolder h = makeNavItem(m.id(), m.iconName(), m.action());
            activeRows.add(h);
            navList.addView(h.row, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        }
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
        for (NavItemHolder item : activeRows) {
            item.label.setText(UiCopy.navPageTitle(item.id));
        }
        accountFooter.applyTheme(theme);
        syncActiveMode(activeMode);
    }

    void syncActiveMode(SessionDrawerView.Mode activeMode) {
        this.lastActiveMode = activeMode != null ? activeMode : SessionDrawerView.Mode.SESSIONS;
        SkinRules rules = theme.tokens.rules;
        SkinRules.DrawerStyle ds = rules.drawerStyle();
        float radius = theme.dpF(ds.navActiveCornerDp());

        for (NavItemHolder item : activeRows) {
            boolean active = !activePage.isEmpty() && activePage.equals(item.id);
            if (!active && this.lastActiveMode == SessionDrawerView.Mode.BOOKMARKS && "bookmarks".equals(item.id)) {
                active = true;
            }
            styleNavHolder(item, active, rules, radius);
        }
    }

    private void styleNavHolder(NavItemHolder item, boolean active, SkinRules rules, float radius) {
        int fill = rules.navActiveFill(theme.tokens, active);
        int fgCol = rules.navItemTextColor(theme.tokens, active);
        item.bg.setStyle(fill, radius, 0, Color.TRANSPARENT, 0, theme.accent);
        item.label.setTextColor(fgCol);
        item.label.setTextSize(TypedValue.COMPLEX_UNIT_SP, theme.uiSp(15f));
        item.label.setTypeface(active ? theme.uiBoldTypeface : theme.uiTypeface);
        item.icon.setVisibility(View.VISIBLE);
        ThemeIcons.applyTo(item.icon, item.iconName, fgCol);
    }

    private NavItemHolder makeNavItem(String id, String iconName, Runnable onClick) {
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
        tv.setText(UiCopy.navPageTitle(id));
        tv.setSingleLine(true);
        tv.setEllipsize(TextUtils.TruncateAt.END);
        tv.setIncludeFontPadding(false);
        row.addView(tv, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        NavItemHolder holder = new NavItemHolder(id, iconName, row, iv, tv);
        row.setBackground(holder.bg);
        return holder;
    }
}
