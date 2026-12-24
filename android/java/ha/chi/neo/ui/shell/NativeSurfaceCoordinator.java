package ha.chi.neo.ui.shell;

import android.app.Activity;
import android.content.ActivityNotFoundException;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.ComponentCallbacks2;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import ha.chi.neo.ui.theme.UiToast;

import ha.chi.neo.NativeHostBridge;
import ha.chi.neo.ui.composer.ComposerView;
import ha.chi.neo.ui.drawer.SessionDrawerView;
import ha.chi.neo.ui.model.LiveStatusModels;
import ha.chi.neo.ui.model.SessionSummary;
import ha.chi.neo.ui.settings.NativeSettingsOverlay;
import ha.chi.neo.ui.settings.SettingsHost;
import ha.chi.neo.ui.theme.NativeTheme;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

/**
 * Coordinates the 100% native center-page host (all 9 center management pages)
 * and the 100% native 9-category settings overlay (zero WebView for A+B!).
 */
public final class NativeSurfaceCoordinator {
    static final int REQ_SURFACE_FILE = 23;
    static final int REQ_PATH_SAVE_AS = 1802;
    private static final int REQ_SURFACE_FILE_SLOTS = 64;

    private record PendingFileReq(boolean fromSettings, long ownerGen, Consumer<Uri[]> callback) {}

    interface ShellHooks {
        void onCenterPageVisibilityChanged(boolean open);
        void onOpenFilesAt(String path);
        void onOpenFileSource(String path);
        void onOpenTerminalAt(String cwd);
        default void onOpenTerminalAt(String cwd, String login) { onOpenTerminalAt(cwd); }
        void onOpenDrawerForPinEdit();
        void onCloseOverlayDrawer();
        void onHideKeyboard();
        default void onEvictHiddenTerminal() {}
    }

    private final Activity act;
    private final FrameLayout settingsSlot;
    private final SessionDrawerView drawerView;
    private final NativeChatView chatView;
    private final ComposerView composerView;
    private final NativeWorkspaceTools tools;
    private final NativeWorkspaceController controller;
    private final NativeUiSyncHelper uiSync;
    private final ShellHooks shellHooks;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private final NativeCenterPageHost centerPages;
    private final NativeSettingsOverlay settingsOverlay;

    private NativeTheme theme;
    private long nativePickGen;
    private long settingsPickGen;
    private int fileReqSeq;
    private LiveStatusModels.LiveSnapshot latestSnapshot = LiveStatusModels.LiveSnapshot.EMPTY;
    private final Map<Integer, PendingFileReq> pendingFiles = new LinkedHashMap<>();
    private String restoredSaveAsPath = "";
    private boolean destroyed;

    NativeSurfaceCoordinator(
        Activity act, NativeTheme theme, FrameLayout centerSlot, FrameLayout settingsSlot,
        SessionDrawerView drawerView, NativeChatView chatView, ComposerView composerView,
        NativeWorkspaceTools tools, NativeWorkspaceController controller,
        NativeUiSyncHelper uiSync, ShellHooks shellHooks
    ) {
        this.act = act; this.theme = theme; this.settingsSlot = settingsSlot;
        this.drawerView = drawerView; this.chatView = chatView; this.composerView = composerView;
        this.tools = tools; this.controller = controller;
        this.uiSync = uiSync; this.shellHooks = shellHooks;
        this.centerPages = new NativeCenterPageHost(act, theme, centerSlot, drawerView, chatView,
            composerView, tools, controller, uiSync, shellHooks, createCenterHooks());
        this.settingsOverlay = new NativeSettingsOverlay(act, theme, createSettingsHost());
        settingsSlot.addView(settingsOverlay, new FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        controller.setStreamEventSink(centerPages::onStreamEvent);
        if (tools != null) tools.setSaveAsHandler(this::startPathSaveAs);
    }

    public static boolean shouldRefreshAccountState(String apiPath) {
        return apiPath != null && (apiPath.startsWith("/api/providers")
            || apiPath.startsWith("/api/codex/provider")
            || apiPath.startsWith("/api/login/")
            || apiPath.startsWith("/api/settings")
            || apiPath.startsWith("/api/app/upd_"));
    }

    boolean isSettingsOpen() { return settingsOverlay.isOpen(); }
    boolean isCenterPageOpen() { return centerPages.isOpen(); }

    void updateLiveSnapshot(LiveStatusModels.LiveSnapshot snap) {
        latestSnapshot = snap == null ? LiveStatusModels.LiveSnapshot.EMPTY : snap;
        if (!destroyed) centerPages.onLiveSnapshot(latestSnapshot);
    }

    void notifyQuotaUpdated() {
        if (destroyed) return;
        centerPages.onQuotaSignal();
        settingsOverlay.onQuotaSignal();
    }

    void notifyStop() {
        if (destroyed) return;
        centerPages.onPause();
        settingsOverlay.onPause();
    }

    void notifyResume() {
        if (destroyed) return;
        if (settingsOverlay.isOpen()) settingsOverlay.onResume();
        else centerPages.onResume();
    }

    static boolean shouldEvictStandbyOnTrim(int level) {
        return (level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW
                && level < ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN)
            || level >= ComponentCallbacks2.TRIM_MEMORY_BACKGROUND;
    }

    void onTrimMemory(int level) {
        if (destroyed) return;
        if (shouldEvictStandbyOnTrim(level)) evictStandbyPanes();
    }

    void evictStandbyPanes() {
        centerPages.evictInactive();
        if (shellHooks != null) shellHooks.onEvictHiddenTerminal();
    }

    void openCenterPage(String page, String sub) {
        if (destroyed || !NativeCenterPageHost.isSupportedPage(page)) return;
        centerPages.open(page, sub);
    }

    void closeCenterPageThen(Runnable after) { centerPages.closeThen(after); }

    void openSettings(String cat, boolean triggerIssue, boolean focusProfile) {
        if (destroyed) return;
        String safeCat = NativeSettingsOverlay.isKnownCat(cat) ? cat : "";
        centerPages.onPause();
        prepareBeforeOverlay();
        settingsSlot.setVisibility(View.VISIBLE);
        settingsOverlay.open(safeCat, triggerIssue, focusProfile);
        drawerView.setSettingsOpen(true);
    }

    void closeSettings() {
        if (settingsOverlay.isOpen()) {
            settingsOverlay.close();
            return;
        }
        if (settingsSlot.getVisibility() == View.VISIBLE) finishSettingsClosed(true);
    }

    private void finishSettingsClosed(boolean resumeCenter) {
        long prev = settingsPickGen++;
        cancelPendingFilesFor(true, prev);
        settingsSlot.setVisibility(View.GONE);
        drawerView.setSettingsOpen(false);
        if (resumeCenter && !destroyed && centerPages.isOpen()) centerPages.onResume();
    }

    boolean onBackPressed() {
        if (settingsOverlay.isOpen()) return settingsOverlay.onBackPressed();
        if (centerPages.isOpen()) return centerPages.onBackPressed();
        return false;
    }

    void applyTheme(NativeTheme next) {
        if (next == null) return;
        theme = next;
        centerPages.applyTheme(next);
        settingsOverlay.applyTheme(next);
    }

    void setCenterInsets(int l, int t, int r, int b) { centerPages.setInsets(l, 0, r, b); }
    void setWindowInsets(int l, int t, int r, int b) { settingsOverlay.setInsets(l, t, r, b); }

    void onSaveInstanceState(Bundle out) { PathSaveAsStore.writeToBundle(out, act, restoredSaveAsPath); }
    void onRestoreInstanceState(Bundle in) { restoredSaveAsPath = PathSaveAsStore.readFromBundle(in); }

    public static boolean runGuardedSaveAs(BooleanSupplier tryBegin, BooleanSupplier launch, Runnable clearPending) {
        if (!tryBegin.getAsBoolean()) return false;
        boolean ok = false;
        try {
            ok = launch.getAsBoolean();
            return ok;
        } finally {
            if (!ok && clearPending != null) clearPending.run();
        }
    }

    private boolean startPathSaveAs(String path, String mime) {
        return !destroyed && runGuardedSaveAs(
            () -> PathSaveAsStore.tryBegin(act, path),
            () -> NativePathRouteHelper.startSaveAs(act, REQ_PATH_SAVE_AS, path, mime),
            () -> PathSaveAsStore.clearPending(act));
    }

    void onOpenPath(String path, int line) {
        if (destroyed || path == null || path.isEmpty()) return;
        if (tools != null && tools.openPath(path, line)) return;
        shellHooks.onOpenFileSource(path);
    }

    boolean onActivityResult(int req, int res, Intent data) {
        if (req == REQ_PATH_SAVE_AS) {
            String bundlePath = restoredSaveAsPath;
            restoredSaveAsPath = "";
            PathSaveAsStore.Resolution r = PathSaveAsStore.consumeAndResolve(act, res, data, bundlePath);
            if (!destroyed) {
                if (r.outcome() == PathSaveAsStore.Outcome.READY) NativePathRouteHelper.finishSaveAs(act, r.sourcePath(), res, data);
                else if (r.outcome() == PathSaveAsStore.Outcome.STATE_LOST) PathSaveAsStore.handleLostState(act, data);
            }
            return true;
        }
        if (req < REQ_SURFACE_FILE || req >= REQ_SURFACE_FILE + REQ_SURFACE_FILE_SLOTS) return false;
        PendingFileReq entry = pendingFiles.remove(req);
        if (entry != null) {
            boolean aliveOwner = !destroyed && (entry.fromSettings()
                ? (settingsOverlay.isOpen() && entry.ownerGen() == settingsPickGen)
                : (centerPages.isOpen() && entry.ownerGen() == nativePickGen));
            Uri[] uris = aliveOwner ? NativeHostBridge.extractPickedUris(act, res, data) : null;
            deliverPickedUris(entry, uris);
        }
        return true;
    }

    void destroy() {
        destroyed = true;
        ui.removeCallbacksAndMessages(null);
        List<PendingFileReq> all = new ArrayList<>(pendingFiles.values());
        pendingFiles.clear();
        for (PendingFileReq req : all) deliverPickedUris(req, null);
        settingsOverlay.destroy();
        settingsSlot.removeAllViews();
        settingsSlot.setVisibility(View.GONE);
        centerPages.destroy();
    }

    private void prepareBeforeOverlay() {
        shellHooks.onCloseOverlayDrawer();
        composerView.dismissOverlaysIfOpen();
        NativeDetailDialogs.dismissQuotaPopover();
        shellHooks.onHideKeyboard();
    }

    private void deliverPickedUris(PendingFileReq req, Uri[] uris) {
        if (req.callback() != null) {
            try { req.callback().accept(uris); } catch (RuntimeException ignored) { /* Page/overlay closed before result */ }
        }
    }

    private void cancelPendingFilesFor(boolean fromSettings, long gen) {
        List<PendingFileReq> toCancel = new ArrayList<>();
        Iterator<Map.Entry<Integer, PendingFileReq>> it = pendingFiles.entrySet().iterator();
        while (it.hasNext()) {
            PendingFileReq req = it.next().getValue();
            if (req.fromSettings() == fromSettings && req.ownerGen() == gen) {
                it.remove();
                toCancel.add(req);
            }
        }
        for (PendingFileReq req : toCancel) deliverPickedUris(req, null);
    }

    private int allocateFileReqCode() {
        for (int i = 0; i < REQ_SURFACE_FILE_SLOTS; i++) {
            int code = REQ_SURFACE_FILE + ((fileReqSeq++) & (REQ_SURFACE_FILE_SLOTS - 1));
            if (!pendingFiles.containsKey(code)) return code;
        }
        int code = REQ_SURFACE_FILE + ((fileReqSeq++) & (REQ_SURFACE_FILE_SLOTS - 1));
        PendingFileReq stale = pendingFiles.remove(code);
        if (stale != null) deliverPickedUris(stale, null);
        return code;
    }

    private void launchFilePick(boolean fromSettings, Intent intent, Consumer<Uri[]> callback) {
        if (destroyed || callback == null) return;
        long gen = fromSettings ? settingsPickGen : nativePickGen;
        cancelPendingFilesFor(fromSettings, gen);
        int reqCode = allocateFileReqCode();
        pendingFiles.put(reqCode, new PendingFileReq(fromSettings, gen, callback));
        try {
            act.startActivityForResult(intent, reqCode);
        } catch (RuntimeException unavailable) {
            pendingFiles.remove(reqCode);
            callback.accept(null);
        }
    }

    private NativeCenterPageHost.CoordinatorHooks createCenterHooks() {
        return new NativeCenterPageHost.CoordinatorHooks() {
            @Override public void onOpenSettings(String cat, boolean triggerIssue, boolean focusProfile) { openSettings(cat, triggerIssue, focusProfile); }
            @Override public void onOpenPath(String path, int line) { NativeSurfaceCoordinator.this.onOpenPath(path, line); }
            @Override public void onCenterPageVisibilityChanged(boolean open) { shellHooks.onCenterPageVisibilityChanged(open); }
            @Override public void onCloseSettingsIfOpen() { if (settingsOverlay.isOpen()) closeSettings(); }
            @Override public void onPrepareBeforeOpen() { prepareBeforeOverlay(); }
            @Override public void onCancelPendingFilePicks() {
                long prev = nativePickGen++;
                cancelPendingFilesFor(false, prev);
            }
            @Override public void onPickFiles(Intent intent, Consumer<Uri[]> callback) { launchFilePick(false, intent, callback); }
        };
    }

    private SettingsHost createSettingsHost() {
        return new SettingsHost() {
            @Override public void closeSettings() { if (!destroyed) finishSettingsClosed(true); }

            @Override public void openPage(String page, String sub) {
                if (destroyed) return;
                finishSettingsClosed(true);
                openCenterPage(page, sub);
            }

            @Override public void openSession(String sessionId, String query) {
                if (destroyed || sessionId == null || sessionId.isEmpty()) return;
                finishSettingsClosed(true);
                controller.onSwitchToSession(
                    new SessionSummary(sessionId, "", 0L, 0L, false, 0, ""), query == null ? "" : query);
            }

            @Override public void openTerminal(String cwd, String login) {
                if (destroyed) return;
                finishSettingsClosed(true);
                shellHooks.onOpenTerminalAt(cwd == null ? "" : cwd, login == null ? "" : login);
            }

            @Override public void openBrowser(String url) {
                if (destroyed) return;
                finishSettingsClosed(true);
                if (tools != null) tools.browser(url == null ? "" : url);
            }

            @Override public void openExternalUrl(String url) {
                if (destroyed || url == null || url.trim().isEmpty()) return;
                try { act.startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(url.trim()))); }
                catch (ActivityNotFoundException | SecurityException | IllegalArgumentException e) {
                    toast(NativeTheme.t("这台设备上没有能处理它的应用"));
                }
            }

            @Override public void editNavPins() {
                if (destroyed) return;
                finishSettingsClosed(true);
                shellHooks.onOpenDrawerForPinEdit();
            }

            @Override public void onThemePreferenceChanged() {
                if (destroyed) return;
                NativeHostBridge.syncThemePrefs(act);
                chatView.applySelectedTheme(NativeTheme.defaultTheme(act));
                UserFontSync.ensureActiveCached(act, () -> { if (!destroyed) chatView.applySelectedTheme(NativeTheme.defaultTheme(act)); });
            }

            @Override public void onUiPrefChanged(String key, Object value) { if (!destroyed) uiSync.applyUiChange(key, value); }
            @Override public void onProfileChanged(String profileJson) { if (!destroyed) uiSync.applyStoredProfile(profileJson); }

            @Override public void onLanguageChanged(String lang) {
                if (destroyed) return;
                if (lang != null && !lang.isEmpty()) NativeHostBridge.setLang(lang);
                evictStandbyPanes();
                centerPages.onLanguageChanged();
                settingsOverlay.onLanguageChanged();
                uiSync.refreshAccountState();
                chatView.applySelectedTheme(NativeTheme.defaultTheme(act));
            }

            @Override public void onDataMutated(String apiPath) {
                if (destroyed) return;
                controller.onSurfaceDataMutated(apiPath);
                if (shouldRefreshAccountState(apiPath)) uiSync.refreshAccountState();
            }

            @Override public void pickFiles(String mime, boolean multiple, Consumer<Uri[]> callback) {
                if (destroyed || callback == null) return;
                Intent intent = NativeHostBridge.pickFilesIntent(multiple);
                intent.setType((mime == null || mime.trim().isEmpty()) ? "*/*" : mime.trim());
                launchFilePick(true, intent, callback);
            }

            @Override public void requestPickDevkit() { if (!destroyed) NativeHostBridge.requestPickDevkit(act); }
            @Override public void requestUninstall(String item) { if (!destroyed) NativeHostBridge.requestUninstall(act, item == null ? "" : item); }
            @Override public void saveAsBytes(byte[] data, String suggestedName, String mime) {
                if (!destroyed) NativeSaveAsHelper.startSaveBytes(act, data, suggestedName, mime, null);
            }

            @Override public void toast(String message) {
                if (destroyed || message == null || message.isEmpty()) return;
                if (Looper.myLooper() == Looper.getMainLooper()) UiToast.show(act, theme, message);
                else ui.post(() -> { if (!destroyed) UiToast.show(act, theme, message); });
            }

            @Override public void copyText(String label, String text) {
                if (destroyed || text == null) return;
                ClipboardManager cm = (ClipboardManager) act.getSystemService(Context.CLIPBOARD_SERVICE);
                if (cm != null) cm.setPrimaryClip(ClipData.newPlainText(label == null ? NativeTheme.appLabel() : label, text));
                toast(NativeTheme.t("已复制"));
            }

            @Override public int currentVisitToken() { return 0; }
            @Override public boolean isCatVisible(String catId, int visitToken) { return false; }
        };
    }
}
