package ha.chi.neo.ui.settings;

import android.content.Context;
import android.graphics.drawable.GradientDrawable;
import android.os.Handler;
import android.os.Looper;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import ha.chi.neo.ui.net.SettingsOpsClient;
import ha.chi.neo.ui.theme.NativeTheme;
import ha.chi.neo.ui.theme.SkinPageMetrics;
import ha.chi.neo.ui.theme.ThemeIcons;
import ha.chi.neo.ui.theme.UiCopy;
import ha.chi.neo.ui.widgets.PageShellKit;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 原生全窗 9 分类设置覆盖层（680dp 断点响应式：宽屏居中黄金比例双栏卡片 / 窄屏全屏两级推入）。
 * 单调 visitToken 取消过时异步响应；可插拔 PaneFactory 注册表支持各分类懒加载。
 */
public final class NativeSettingsOverlay extends FrameLayout {
    private static final int MP = ViewGroup.LayoutParams.MATCH_PARENT;
    private static final int WC = ViewGroup.LayoutParams.WRAP_CONTENT;

    @FunctionalInterface
    public interface PaneFactory {
        SettingsCatPane create(Context ctx, NativeTheme theme, SettingsHost host);
    }

    private final Context appCtx;
    private final SettingsHost outerHost;
    private final SettingsHost paneHost;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final ExecutorService probeIo = Executors.newSingleThreadExecutor(r -> {
        Thread th = new Thread(r, "hachineo-set-probe");
        th.setDaemon(true);
        return th;
    });
    private final AtomicInteger visitToken = new AtomicInteger(0);
    private final AtomicInteger discoverGen = new AtomicInteger(0);
    private final Map<String, PaneFactory> factories = new LinkedHashMap<>();
    private final Map<String, SettingsCatPane> panes = new LinkedHashMap<>();
    private final Map<String, NativeSettingsOverlayHelper.NavRow> navRows = new LinkedHashMap<>();
    private final LinearLayout sheet, headerBar, bodyRow, navList;
    private final ScrollView navScroll;
    private final FrameLayout paneHostView;
    private final View headerDivider, railDivider;
    private final ImageView backBtn, closeBtn;
    private final TextView titleView;
    private final GradientDrawable sheetBg = new GradientDrawable(), navCardBg = new GradientDrawable();
    private NativeTheme theme;
    private PageShellKit.EmptyState placeholderView;
    private SettingsCatPane activePane;
    private String activeCat, lastWideCat = "general";
    private boolean opened, wideMode;
    private volatile boolean destroyed, paused;
    private int insetL, insetT, insetR, insetB;
    private final Runnable deferredLayoutSync = () -> {
        if (!destroyed && getWidth() > 0 && getHeight() > 0) syncResponsiveMode(getWidth(), getHeight(), true);
    };

    public NativeSettingsOverlay(Context ctx, NativeTheme theme, SettingsHost host) {
        super(ctx);
        Context app = ctx.getApplicationContext();
        this.appCtx = app != null ? app : ctx;
        this.theme = theme;
        this.outerHost = host;
        this.paneHost = NativeSettingsOverlayHelper.createHostProxy(outerHost, new NativeSettingsOverlayHelper.ProxyDelegate() {
            @Override public void closeOverlay() { NativeSettingsOverlay.this.close(); }
            @Override public void closeOverlaySilent() { closeInternal(false); }
            @Override public int currentVisitToken() { return visitToken.get(); }
            @Override public boolean isCatVisible(String catId, int visit) {
                return !destroyed && opened && !paused && catId != null && catId.equals(activeCat) && visit == visitToken.get();
            }
            @Override public void onUpdateBadge(String catId, String text, boolean hl) {
                invalidateUpdateProbe(catId, discoverGen);
                NativeSettingsOverlay.this.updateCategoryBadge(catId, text, hl);
            }
            @Override public void switchCategory(String catId) { selectCategory(catId, false, false); }
        });

        setVisibility(GONE);
        setClickable(true);
        setFocusable(true);
        setClipChildren(false);
        setClipToPadding(false);
        setOnClickListener(v -> { if (wideMode && opened) close(); });

        sheet = new LinearLayout(ctx);
        sheet.setOrientation(LinearLayout.VERTICAL);
        sheet.setClickable(true);
        sheet.setFocusable(true);
        sheet.setClipChildren(false);
        sheet.setClipToPadding(false);

        headerBar = new LinearLayout(ctx);
        headerBar.setOrientation(LinearLayout.HORIZONTAL);
        headerBar.setGravity(Gravity.CENTER_VERTICAL);
        backBtn = NativeSettingsOverlayHelper.makeIconBtn(ctx, theme, "返回", () -> {
            if (!wideMode && activeCat != null) selectCategory(null, false, false);
        });
        backBtn.setVisibility(GONE);
        titleView = NativeSettingsOverlayHelper.makeTv(ctx, theme, 16.5f, true, theme.fg);
        titleView.setSingleLine(true);
        titleView.setEllipsize(TextUtils.TruncateAt.END);
        closeBtn = NativeSettingsOverlayHelper.makeIconBtn(ctx, theme, "关闭", this::close);
        headerBar.addView(backBtn, NativeSettingsOverlayHelper.lp(theme.dp(36), theme.dp(36), 0, 0, theme.dp(4), 0));
        headerBar.addView(titleView, new LinearLayout.LayoutParams(0, WC, 1f));
        headerBar.addView(closeBtn, NativeSettingsOverlayHelper.lp(theme.dp(36), theme.dp(36), theme.dp(4), 0, 0, 0));
        sheet.addView(headerBar, new LinearLayout.LayoutParams(MP, WC));
        headerDivider = new View(ctx);
        sheet.addView(headerDivider, new LinearLayout.LayoutParams(MP, theme.borderPx(1f)));

        bodyRow = new LinearLayout(ctx);
        bodyRow.setOrientation(LinearLayout.HORIZONTAL);
        bodyRow.setClipChildren(false);
        bodyRow.setClipToPadding(false);

        navScroll = new ScrollView(ctx);
        navScroll.setOverScrollMode(OVER_SCROLL_NEVER);
        navScroll.setClipChildren(false);
        navScroll.setClipToPadding(false);

        navList = new LinearLayout(ctx);
        navList.setOrientation(LinearLayout.VERTICAL);
        navList.setClipChildren(false);
        navList.setClipToPadding(false);
        NativeSettingsOverlayHelper.buildNavRows(ctx, theme, navList, navRows, id -> selectCategory(id, false, false));
        navScroll.addView(navList, new ViewGroup.LayoutParams(MP, WC));
        bodyRow.addView(navScroll, new LinearLayout.LayoutParams(theme.dp(SkinPageMetrics.SETTINGS_RAIL_W_DP), MP));

        railDivider = new View(ctx);
        bodyRow.addView(railDivider, new LinearLayout.LayoutParams(theme.borderPx(1f), MP));

        paneHostView = new FrameLayout(ctx);
        paneHostView.setClipChildren(false);
        paneHostView.setClipToPadding(false);
        bodyRow.addView(paneHostView, new LinearLayout.LayoutParams(0, MP, 1f));
        sheet.addView(bodyRow, new LinearLayout.LayoutParams(MP, 0, 1f));
        addView(sheet, new LayoutParams(MP, MP));

        registerPaneFactory("general", GeneralSettingsPane::new);
        registerPaneFactory("provider", ProviderSettingsPane::new);
        registerPaneFactory("claude", BehaviorSettingsPane::new);
        registerPaneFactory("run", RunSettingsPane::new);
        registerPaneFactory("storage", StorageSettingsPane::new);
        registerPaneFactory("device", DeviceSettingsPane::new);
        registerPaneFactory("update", UpdateSettingsPane::new);
        registerPaneFactory("usage", UsageSettingsPane::new);
        registerPaneFactory("trouble", TroubleSettingsPane::new);
        applyTheme(theme);
    }

    public void registerPaneFactory(String catId, PaneFactory factory) {
        if (catId == null || catId.isEmpty() || factory == null) return;
        factories.put(catId, factory);
        SettingsCatPane old = panes.remove(catId);
        if (old != null) {
            if (old == activePane) {
                old.onLeave();
                paneHostView.removeAllViews();
                activePane = null;
            }
            old.destroy();
        }
    }

    public boolean isOpen() { return opened; }

    public static String resolveInitialCategory(String cat, boolean wideMode, String lastWideCat) {
        if (isKnownCat(cat)) return cat;
        if (!wideMode) return null;
        return (lastWideCat != null && isKnownCat(lastWideCat)) ? lastWideCat : "general";
    }

    public static boolean shouldProbeUpdateBadge(String activeCat) { return !"update".equals(activeCat); }

    public static int invalidateUpdateProbe(String catId, AtomicInteger gen) {
        if (gen == null) return 0;
        return "update".equals(catId) ? gen.incrementAndGet() : gen.get();
    }

    public static boolean canApplyUpdateProbe(int probeGen, AtomicInteger gen) {
        return gen != null && gen.get() == probeGen;
    }

    public static boolean isKnownCat(String id) {
        return id != null && NativeSettingsOverlayHelper.findSpec(id) != null;
    }

    public void open(String cat, boolean triggerIssue, boolean focusProfile) {
        if (destroyed) return;
        boolean wasOpen = opened;
        opened = true;
        paused = false;
        setVisibility(VISIBLE);
        int w = NativeSettingsOverlayHelper.resolveWidth(this, getWidth());
        int h = NativeSettingsOverlayHelper.resolveHeight(this, getHeight());
        wideMode = computeWide(w);
        String target = resolveInitialCategory(cat, wideMode, lastWideCat);
        if (!wasOpen) {
            activeCat = null;
            activePane = null;
            if (target == null) navScroll.scrollTo(0, 0);
        }
        syncLayoutChrome(w, h);
        selectCategory(target, triggerIssue, focusProfile);
        if (shouldProbeUpdateBadge(activeCat)) probeUpdateBadge();
    }

    public void close() { if (opened) closeInternal(true); }

    private void closeInternal(boolean notifyHost) {
        if (!opened) return;
        opened = false;
        visitToken.incrementAndGet();
        discoverGen.incrementAndGet();
        if (activePane != null) { activePane.onLeave(); activePane = null; }
        activeCat = null;
        paneHostView.removeAllViews();
        setVisibility(GONE);
        if (notifyHost && outerHost != null) outerHost.closeSettings();
    }

    public void onPause() {
        if (!opened || destroyed) return;
        paused = true;
        visitToken.incrementAndGet();
        discoverGen.incrementAndGet();
        if (activePane != null) activePane.onPause();
    }

    public void onResume() {
        if (!opened || destroyed || !paused) return;
        paused = false;
        int visit = visitToken.incrementAndGet();
        if (activePane != null && activeCat != null) activePane.onResume(visit);
    }

    public void onQuotaSignal() {
        if (!destroyed && opened && !paused && activePane != null) activePane.onQuotaSignal();
    }

    public boolean onBackPressed() {
        if (!opened || destroyed) return false;
        if (activePane != null && activePane.onBackPressed()) return true;
        if (!wideMode && activeCat != null) { selectCategory(null, false, false); return true; }
        close();
        return true;
    }

    public void setInsets(int l, int t, int r, int b) {
        int nl = Math.max(0, l), nt = Math.max(0, t), nr = Math.max(0, r), nb = Math.max(0, b);
        if (nl == insetL && nt == insetT && nr == insetR && nb == insetB) return;
        insetL = nl; insetT = nt; insetR = nr; insetB = nb;
        syncResponsiveMode(getWidth(), getHeight(), false);
    }

    public void applyTheme(NativeTheme next) {
        if (next == null) return;
        theme = next;
        NativeSettingsOverlayHelper.styleTv(titleView, next, 16.5f, true, next.fg);
        ThemeIcons.applyTo(backBtn, "ic_chev_left", next.fgSub);
        ThemeIcons.applyTo(closeBtn, "ic_close", next.fgSub);
        headerDivider.setBackgroundColor(next.divider);
        railDivider.setBackgroundColor(next.divider);
        NativeSettingsOverlayHelper.setDividerDim(headerDivider, next, false);
        NativeSettingsOverlayHelper.setDividerDim(railDivider, next, true);
        if (placeholderView != null) placeholderView.applyTheme(next);
        for (SettingsCatPane p : panes.values()) p.applyTheme(next);
        syncResponsiveMode(getWidth(), getHeight(), false);
        syncNavRows();
    }

    public void onLanguageChanged() {
        backBtn.setContentDescription(NativeTheme.t("返回"));
        closeBtn.setContentDescription(UiCopy.close());
        for (SettingsCatPane p : panes.values()) p.onLanguageChanged();
        syncHeaderTitle();
        syncNavRows();
    }

    public void updateCategoryBadge(String catId, String badgeText, boolean highlight) {
        NativeSettingsOverlayHelper.NavRow nr = navRows.get(catId);
        if (nr != null) {
            nr.badgeText = badgeText == null ? "" : badgeText.trim();
            nr.badgeHighlight = highlight;
            NativeSettingsOverlayHelper.syncNavRow(nr, theme, wideMode, activeCat);
        }
    }

    public void destroy() {
        destroyed = true;
        opened = false;
        visitToken.incrementAndGet();
        discoverGen.incrementAndGet();
        removeCallbacks(deferredLayoutSync);
        mainHandler.removeCallbacksAndMessages(null);
        probeIo.shutdownNow();
        if (activePane != null) { activePane.onLeave(); activePane = null; }
        for (SettingsCatPane p : panes.values()) p.destroy();
        panes.clear();
        paneHostView.removeAllViews();
    }

    @Override
    protected void onSizeChanged(int w, int h, int oldw, int oldh) {
        super.onSizeChanged(w, h, oldw, oldh);
        if (w <= 0 || h <= 0) return;
        if (isInLayout()) { removeCallbacks(deferredLayoutSync); post(deferredLayoutSync); }
        else syncResponsiveMode(w, h, true);
    }

    private void selectCategory(String catId, boolean triggerAction, boolean focusTarget) {
        if (destroyed) return;
        String nextCat = isKnownCat(catId) ? catId : (wideMode ? "general" : null);
        if (nextCat != null) lastWideCat = nextCat;
        invalidateUpdateProbe(nextCat, discoverGen);
        boolean sameCat = (nextCat == null && activeCat == null) || (nextCat != null && nextCat.equals(activeCat));
        if (sameCat && !triggerAction && !focusTarget && (nextCat == null || activePane != null || paneHostView.getChildCount() > 0)) {
            syncModeVisibility(); syncHeaderTitle(); syncNavRows(); return;
        }
        int visit = visitToken.incrementAndGet();
        if (activePane != null) { activePane.onLeave(); activePane = null; }
        activeCat = nextCat;
        paneHostView.removeAllViews();
        if (activeCat != null) {
            SettingsCatPane pane = getOrCreatePane(activeCat);
            if (pane != null) {
                activePane = pane;
                View v = pane.asView();
                if (v.getParent() instanceof ViewGroup vg) vg.removeView(v);
                paneHostView.addView(v, new FrameLayout.LayoutParams(MP, MP));
                pane.onEnter(visit, triggerAction, focusTarget);
            } else {
                NativeSettingsOverlayHelper.CatSpec sp = NativeSettingsOverlayHelper.findSpec(activeCat);
                if (placeholderView == null) placeholderView = new PageShellKit.EmptyState(getContext(), theme, "", "", "");
                placeholderView.setContent(
                    sp != null ? sp.icon() : "ic_settings",
                    sp != null ? NativeTheme.t(sp.labelKey()) : activeCat,
                    NativeTheme.t("暂不可用")
                );
                placeholderView.applyTheme(theme);
                paneHostView.addView(placeholderView, new FrameLayout.LayoutParams(MP, MP));
            }
        } else navScroll.scrollTo(0, 0);
        syncModeVisibility();
        syncHeaderTitle();
        syncNavRows();
    }

    private SettingsCatPane getOrCreatePane(String catId) {
        SettingsCatPane cached = panes.get(catId);
        if (cached != null) return cached;
        PaneFactory fac = factories.get(catId);
        SettingsCatPane created = fac != null ? fac.create(getContext(), theme, paneHost) : null;
        if (created != null) { created.applyTheme(theme); panes.put(catId, created); }
        return created;
    }

    private void probeUpdateBadge() {
        if (destroyed || !opened || paused || !shouldProbeUpdateBadge(activeCat)) return;
        int myGen = discoverGen.incrementAndGet();
        try {
            probeIo.execute(() -> {
                SettingsOpsClient.UpdateStatusResult res = SettingsOpsClient.fetchUpdateStatus(appCtx);
                if (destroyed || paused || !canApplyUpdateProbe(myGen, discoverGen) || !res.ok() || res.status() == null) return;
                int n = res.status().availableCount();
                mainHandler.post(() -> {
                    if (!destroyed && opened && !paused && canApplyUpdateProbe(myGen, discoverGen)) {
                        updateCategoryBadge("update", n > 0 ? String.valueOf(n) : "", n > 0);
                    }
                });
            });
        } catch (RejectedExecutionException ignored) { /* 销毁过程中忽略更新徽标探测 */ }
    }

    private void syncResponsiveMode(int totalW, int totalH, boolean fromLayout) {
        if (destroyed) return;
        if (fromLayout && isInLayout()) { removeCallbacks(deferredLayoutSync); post(deferredLayoutSync); return; }
        int w = NativeSettingsOverlayHelper.resolveWidth(this, totalW);
        int h = NativeSettingsOverlayHelper.resolveHeight(this, totalH);
        boolean nextWide = computeWide(w), modeChanged = nextWide != wideMode;
        wideMode = nextWide;
        if (!fromLayout || modeChanged || wideMode) syncLayoutChrome(w, h);
        if (opened && wideMode && activeCat == null) selectCategory(lastWideCat != null ? lastWideCat : "general", false, false);
        else if (modeChanged) { syncNavRows(); syncHeaderTitle(); }
    }

    private void syncLayoutChrome(int totalW, int totalH) {
        NativeSettingsOverlayHelper.syncLayoutChrome(
            this, sheet, headerBar, navScroll, navList, sheetBg, navCardBg,
            theme, wideMode, totalW, totalH, insetL, insetT, insetR, insetB
        );
        syncModeVisibility();
        syncHeaderTitle();
    }

    private void syncModeVisibility() {
        navScroll.setVisibility(wideMode || activeCat == null ? VISIBLE : GONE);
        railDivider.setVisibility(wideMode ? VISIBLE : GONE);
        paneHostView.setVisibility(wideMode || activeCat != null ? VISIBLE : GONE);
        backBtn.setVisibility(!wideMode && activeCat != null ? VISIBLE : GONE);
        closeBtn.setVisibility(VISIBLE);
    }

    private void syncHeaderTitle() {
        NativeSettingsOverlayHelper.CatSpec sp = (!wideMode && activeCat != null) ? NativeSettingsOverlayHelper.findSpec(activeCat) : null;
        titleView.setText(sp != null ? NativeSettingsOverlayHelper.catLabel(sp) : UiCopy.navSettings());
    }

    private void syncNavRows() {
        for (NativeSettingsOverlayHelper.NavRow nr : navRows.values()) {
            NativeSettingsOverlayHelper.syncNavRow(nr, theme, wideMode, activeCat);
        }
    }

    private boolean computeWide(int wPx) {
        return NativeSettingsOverlayHelper.resolveWidth(this, wPx) / Math.max(1f, theme.density) >= SkinPageMetrics.SETTINGS_BREAKPOINT_DP;
    }
}
