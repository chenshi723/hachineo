package ha.chi.neo.ui.drawer;

import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.Color;
import android.graphics.Rect;
import android.graphics.drawable.GradientDrawable;
import android.os.Handler;
import android.os.Looper;
import android.view.View;
import android.view.ViewGroup;
import android.widget.LinearLayout;

import androidx.annotation.NonNull;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;

import ha.chi.neo.ui.model.DrawerModels;
import ha.chi.neo.ui.model.LiveStatusModels;
import ha.chi.neo.ui.model.SessionSummary;
import ha.chi.neo.ui.theme.NativeTheme;
import ha.chi.neo.ui.theme.SkinRules;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * P2 左栏纯原生会话抽屉（1:1 对齐 Web 左栏结构）：
 * - 顶部 #side-head + 左对齐 #side-new + 竖排 #side-nav（对话 / 书签 / 回收站）
 * - 单行 .sr-item 最近对话列表（时间分组 + 折叠记忆 + 全文搜索 + 书签/回收站）
 * - 底部固定 .side-acct 账户/外观栏（0dp 右边界，由宿主拖拽分割条绘制唯一边线）
 */
public final class SessionDrawerView extends LinearLayout implements DrawerListAdapter.RowListener {
    public enum Mode { SESSIONS, BOOKMARKS, TRASH }

    private static final String PREF_FOLD = "native_drawer_fold_v1";

    private final Context ctx;
    private final DrawerCallbacks callbacks;
    private final SharedPreferences foldPref;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private NativeTheme theme;

    private final DrawerNavViews navViews;
    private final DrawerChromeViews chrome;
    private final View scrollTopDivider;
    private final LinearLayout scrollBody;
    private final RecyclerView rv;
    private final DrawerListAdapter adapter;
    private final GradientDrawable drawerBg = new GradientDrawable();
    private boolean sideScrolled;
    private int rowPadL, rowPadR;

    private Mode mode = Mode.SESSIONS;
    private String filter = "all";
    private String activeSessionId = "";
    private String searchQuery = "";
    private List<SessionSummary> sessions = List.of();
    private int totalSessions;
    private List<DrawerModels.SearchHit> searchHits;
    private int searchTotal;
    private String searchError = "";
    private List<DrawerModels.TrashItem> trashItems = List.of();
    private int trashKeepDays = 30;
    private List<DrawerModels.BookmarkItem> bookmarks = List.of();
    private LiveStatusModels.LiveSnapshot liveSnapshot = LiveStatusModels.LiveSnapshot.EMPTY;
    private List<String> visibleMiscIds = List.of();
    private final Map<String, Boolean> foldState = new HashMap<>();
    private int insetL, insetT, insetR, insetB;
    private String lastAppliedLang = "";
    private Runnable onCloseDrawer;
    private Runnable onOpenAppearance;

    public SessionDrawerView(Context ctx, NativeTheme theme, String headerTitle, DrawerCallbacks callbacks) {
        super(ctx);
        this.ctx = ctx;
        this.theme = theme;
        this.lastAppliedLang = NativeTheme.lang();
        this.callbacks = callbacks;
        this.foldPref = ctx.getApplicationContext().getSharedPreferences(PREF_FOLD, Context.MODE_PRIVATE);
        setOrientation(VERTICAL);
        setBackground(drawerBg);

        navViews = new DrawerNavViews(
            ctx, theme, headerTitle,
            new DrawerNavViews.NavActionListener() {
                @Override public void onOpenSessions() {
                    if (callbacks != null) callbacks.onOpenSessionsPage();
                }
                @Override public void onOpenProjects() { if (callbacks != null) callbacks.onOpenProjects(); }
                @Override public void onOpenExtensions() { if (callbacks != null) callbacks.onOpenExtensions(); }
                @Override public void onOpenUsage() { if (callbacks != null) callbacks.onOpenUsage(); }
                @Override public void onToggleBookmarks() {
                    if (callbacks != null) callbacks.onOpenBookmarksPage();
                }
                @Override public void onToggleTrash() {
                    switchMode(mode == Mode.TRASH ? Mode.SESSIONS : Mode.TRASH);
                    if (callbacks != null) callbacks.onToggleTrash();
                }
                @Override public void onToggleSearchFilter() {
                    if (callbacks != null) callbacks.onOpenSessionsPage();
                }
            },
            () -> { if (onOpenAppearance != null) onOpenAppearance.run(); }
        );

        scrollBody = new LinearLayout(ctx);
        scrollBody.setOrientation(VERTICAL);
        scrollBody.setLayoutParams(new RecyclerView.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        chrome = new DrawerChromeViews(ctx, theme, headerTitle, this, scrollBody, navViews, new DrawerChromeViews.Listener() {
            @Override public void onNewChat() {
                if (mode != Mode.SESSIONS) switchMode(Mode.SESSIONS);
                if (callbacks != null) callbacks.onNewChat();
            }
            @Override public void onCloseDrawer() { if (onCloseDrawer != null) onCloseDrawer.run(); }
            @Override public void onEmptyTrash() {
                DrawerDialogs.confirmEmptyTrash(ctx, SessionDrawerView.this.theme, trashItems.size(), callbacks);
            }
        });

        scrollTopDivider = new View(ctx);
        scrollTopDivider.setBackgroundColor(Color.TRANSPARENT);
        addView(scrollTopDivider, new LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, theme.borderPx(1f)));

        rv = new RecyclerView(ctx);
        LinearLayoutManager lm = new LinearLayoutManager(ctx);
        lm.setInitialPrefetchItemCount(6);
        rv.setLayoutManager(lm);
        rv.setHasFixedSize(true);
        rv.setItemViewCacheSize(8);
        rv.setItemAnimator(null);
        rv.setClipToPadding(false);
        rv.setOverScrollMode(RecyclerView.OVER_SCROLL_NEVER);
        rv.addItemDecoration(new RecyclerView.ItemDecoration() {
            @Override public void getItemOffsets(@NonNull Rect outRect, @NonNull View view,
                                                 @NonNull RecyclerView parent, @NonNull RecyclerView.State state) {
                if (view == scrollBody) return;
                outRect.left = rowPadL;
                outRect.right = rowPadR;
            }
        });
        rv.addOnScrollListener(new RecyclerView.OnScrollListener() {
            @Override public void onScrolled(@NonNull RecyclerView recyclerView, int dx, int dy) {
                boolean sc = !isDrawerAtTop();
                if (sc != sideScrolled) {
                    sideScrolled = sc;
                    syncScrollTopDivider();
                }
            }
        });
        adapter = new DrawerListAdapter(theme, this, scrollBody);
        rv.setAdapter(adapter);
        addView(rv, new LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        addView(navViews.accountView(), new LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        applyInsetsPadding();
        applyTheme(theme);
    }

    public void setChromeActions(Runnable onCloseDrawer, Runnable onOpenAppearance) {
        this.onCloseDrawer = onCloseDrawer;
        this.onOpenAppearance = onOpenAppearance;
    }

    /** 同步侧栏停靠态：宽屏/平板常驻时显示极轻双折角收起键，手机/窄窗浮层抽屉时隐藏。 */
    public void setDockedMode(boolean docked) {
        chrome.setDockedMode(docked);
    }

    public void setAccountInfo(String subtitle) { navViews.setAccountInfo(subtitle); }
    public void setAccountProfile(String name, String avatarDataUrl) { navViews.setAccountProfile(name, avatarDataUrl); }
    public void setAccountActions(List<DrawerAccountPopover.Action> actions) { navViews.setAccountActions(actions); }
    public void dismissAccountActions() { navViews.dismissAccountActions(); }
    public void setActivePage(String pageId) { navViews.setActivePage(pageId); }
    public void setSettingsOpen(boolean open) { navViews.setSettingsOpen(open); }
    public void setImeFooterTranslationY(float ty) { navViews.setAccountImeTranslationY(ty); }

    private boolean isDrawerAtTop() {
        if (rv.getChildCount() == 0) return true;
        View first = rv.getChildAt(0);
        return first == scrollBody && first.getTop() >= rv.getPaddingTop() - this.theme.dp(2);
    }

    public void applySystemInsets(int left, int top, int right, int bottom) {
        int nl = Math.max(0, left), nt = Math.max(0, top), nr = Math.max(0, right), nb = Math.max(0, bottom);
        if (nl == insetL && nt == insetT && nr == insetR && nb == insetB) return;
        insetL = nl;
        insetT = nt;
        insetR = nr;
        insetB = nb;
        applyInsetsPadding();
    }

    private void applyInsetsPadding() {
        chrome.applyInsets(insetL, insetT, insetR);
        int nextL = theme.dp(8) + insetL;
        int nextR = theme.dp(8) + insetR;
        if (nextL != rowPadL || nextR != rowPadR) {
            rowPadL = nextL;
            rowPadR = nextR;
            rv.invalidateItemDecorations();
        }
        rv.setPadding(0, theme.dp(2), 0, theme.dp(8));
        navViews.applyAccountInsets(insetL, insetR, insetB);
    }

    public void setActiveSessionId(String sid) {
        String next = sid == null ? "" : sid;
        if (!next.equals(activeSessionId)) {
            activeSessionId = next;
            adapter.setActiveSessionIdImmediate(next);
            rebuildRows();
        }
    }

    private String sessionsStatus = "", trashStatus = "", bookmarksStatus = "";

    private void setModeStatus(Mode target, String msg) {
        String safe = msg == null ? "" : msg;
        if (target == Mode.SESSIONS) sessionsStatus = safe;
        else if (target == Mode.TRASH) trashStatus = safe;
        else bookmarksStatus = safe;
        if (mode == target) chrome.setStatusText(safe);
    }

    private String statusForMode(Mode m) {
        return m == Mode.SESSIONS ? sessionsStatus : (m == Mode.TRASH ? trashStatus : bookmarksStatus);
    }

    public void setSessions(List<SessionSummary> list, int total, String statusMsg) {
        this.sessions = list == null ? List.of() : List.copyOf(list);
        this.totalSessions = Math.max(total, this.sessions.size());
        setModeStatus(Mode.SESSIONS, statusMsg);
        if (mode == Mode.SESSIONS) rebuildRows();
    }

    public void setSearchResult(String query, List<DrawerModels.SearchHit> hits, int total, String error) {
        if (!searchQuery.trim().equals(query == null ? "" : query.trim())) return;
        this.searchHits = hits; this.searchTotal = total; this.searchError = error == null ? "" : error;
        if (mode == Mode.SESSIONS) rebuildRows();
    }

    public void setTrash(List<DrawerModels.TrashItem> items, int keepDays, String error) {
        this.trashItems = items == null ? List.of() : List.copyOf(items);
        this.trashKeepDays = keepDays > 0 ? keepDays : 30;
        setModeStatus(Mode.TRASH, error != null && !error.isEmpty() ? NativeTheme.f("回收站读取失败：{0}", error) : "");
        if (mode == Mode.TRASH) rebuildRows();
    }

    public void setBookmarks(List<DrawerModels.BookmarkItem> items, String error) {
        this.bookmarks = items == null ? List.of() : List.copyOf(items);
        setModeStatus(Mode.BOOKMARKS, error != null && !error.isEmpty() ? NativeTheme.f("书签读取失败：{0}", error) : "");
        if (mode == Mode.BOOKMARKS) rebuildRows();
    }

    public void setLiveSnapshot(LiveStatusModels.LiveSnapshot snap) {
        LiveStatusModels.LiveSnapshot next = snap == null ? LiveStatusModels.LiveSnapshot.EMPTY : snap;
        if (Objects.equals(this.liveSnapshot, next)) return;
        this.liveSnapshot = next;
        if (mode == Mode.SESSIONS) rebuildRows();
    }

    public void applyTheme(NativeTheme nextTheme) {
        if (nextTheme == null) return;
        this.theme = nextTheme;
        SkinRules rules = theme.tokens.rules;
        drawerBg.setColor(theme.tokens.bg2);
        if (rules.hasDrawerRightRounding()) {
            float r = theme.dpF(rules.drawerRightRoundingDp());
            boolean rtl = getLayoutDirection() == LAYOUT_DIRECTION_RTL;
            drawerBg.setCornerRadii(rtl
                ? new float[] { r, r, 0f, 0f, 0f, 0f, r, r }
                : new float[] { 0f, 0f, r, r, r, r, 0f, 0f });
        } else {
            drawerBg.setCornerRadius(0f);
        }
        drawerBg.setStroke(0, 0);
        setPadding(0, 0, 0, 0);
        invalidate();

        chrome.applyTheme(theme, mode);
        adapter.updateTheme(theme);
        String curLang = NativeTheme.lang();
        if (!curLang.equals(lastAppliedLang)) {
            lastAppliedLang = curLang;
            rebuildRows();
        }
        syncScrollTopDivider();
        applyInsetsPadding();
    }

    private void syncScrollTopDivider() {
        scrollTopDivider.setBackgroundColor(sideScrolled ? theme.tokens.border : Color.TRANSPARENT);
    }

    public void destroy() {
        navViews.destroy();
        ui.removeCallbacksAndMessages(null);
    }

    private void switchMode(Mode next) {
        if (mode == next) return;
        mode = next;
        chrome.updateModeVisibility(mode);
        chrome.syncNavMode(mode);
        chrome.setStatusText(statusForMode(mode));
        refreshCurrentTab();
        rebuildRows();
    }

    public void refreshCurrentTab() {
        if (callbacks == null) return;
        if (mode == Mode.SESSIONS) {
            if (!searchQuery.trim().isEmpty()) callbacks.onSearchSessions(searchQuery.trim());
            else callbacks.onRefreshSessions();
        } else if (mode == Mode.TRASH) {
            callbacks.onLoadTrash();
        } else {
            callbacks.onLoadBookmarks();
        }
    }

    private void rebuildRows() {
        if (mode == Mode.TRASH) {
            chrome.updateTrashBar(trashKeepDays, trashItems.isEmpty());
            adapter.submitList(DrawerRowBuilder.buildTrashRows(trashItems));
            return;
        }
        if (mode == Mode.BOOKMARKS) {
            adapter.submitList(DrawerRowBuilder.buildBookmarkRows(bookmarks, sessions));
            return;
        }
        boolean showSrHint = !DrawerRowStyleHelper.isSrHintSeen(ctx);
        DrawerRowBuilder.SessionBuildResult res = DrawerRowBuilder.buildSessionRows(
            sessions, totalSessions, activeSessionId, filter, searchQuery,
            searchHits, searchTotal, searchError, liveSnapshot, this::isGroupFolded, showSrHint
        );
        visibleMiscIds = res.clearableMiscIds();
        adapter.submitList(res.rows());
    }

    private boolean isGroupFolded(String key) {
        Boolean cached = foldState.get(key);
        if (cached != null) return cached;
        boolean val = foldPref.getBoolean(key, key.startsWith("m:"));
        foldState.put(key, val);
        return val;
    }

    @Override
    public void onToggleGroup(String groupKey) {
        boolean next = !isGroupFolded(groupKey);
        foldState.put(groupKey, next);
        foldPref.edit().putBoolean(groupKey, next).apply();
        rebuildRows();
    }

    @Override public void onClearMiscClicked() { DrawerDialogs.confirmClearMisc(ctx, theme, visibleMiscIds, trashKeepDays, callbacks); }
    @Override public void onSessionClicked(SessionSummary summary, boolean hasHit) {
        if (callbacks != null) callbacks.onSelectSession(summary, hasHit ? searchQuery.trim() : "");
    }
    @Override public void onSessionMenuClicked(SessionSummary summary) { onSessionMenuClicked(null, summary); }
    @Override public void onSessionMenuClicked(View anchor, SessionSummary summary) {
        DrawerRowStyleHelper.markSrHintSeen(ctx);
        if (mode == Mode.SESSIONS) rebuildRows();
        DrawerDialogs.showSessionMenu(ctx, theme, anchor, summary, callbacks);
    }
    @Override public void onRestoreTrash(String id) { if (callbacks != null) callbacks.onRestoreTrash(id); }
    @Override public void onPurgeTrash(String id) { DrawerDialogs.confirmPurgeSingle(ctx, theme, id, callbacks); }
    @Override public void onBookmarkClicked(DrawerModels.BookmarkItem item) { if (callbacks != null) callbacks.onOpenBookmark(item); }
    @Override public void onDeleteBookmark(String id) { if (callbacks != null) callbacks.onDeleteBookmark(id); }
    @Override public void onLoadMoreClicked() { if (callbacks != null) callbacks.onLoadMoreSessions(); }
}
