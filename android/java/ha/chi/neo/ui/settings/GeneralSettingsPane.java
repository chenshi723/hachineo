package ha.chi.neo.ui.settings;

import android.content.Context;
import android.graphics.Bitmap;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.ScrollView;

import ha.chi.neo.NativeHostBridge;
import ha.chi.neo.ui.model.SettingsDeviceModels;
import ha.chi.neo.ui.model.SettingsGeneralModels;
import ha.chi.neo.ui.model.UiPrefsCodec;
import ha.chi.neo.ui.net.SettingsCoreClient;
import ha.chi.neo.ui.theme.NativeTheme;
import ha.chi.neo.ui.theme.SkinPageMetrics;
import ha.chi.neo.ui.theme.ThemePrefs;
import ha.chi.neo.ui.theme.UiCopy;
import ha.chi.neo.ui.theme.UiMotion;
import ha.chi.neo.ui.theme.UiPrefsStore;
import ha.chi.neo.ui.widgets.FormControlsKit;
import ha.chi.neo.ui.widgets.PageShellKit;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.Function;

/** 原生「设置 → 通用」分类页（完整覆盖 09c-settings-appearance.js & 09-settings.js 全部 16 项设置）。 */
public final class GeneralSettingsPane extends FrameLayout implements SettingsCatPane {
    private static final String CAT_ID = "general";
    private static final int MP = ViewGroup.LayoutParams.MATCH_PARENT;
    private static final int WC = ViewGroup.LayoutParams.WRAP_CONTENT;

    private final Context appCtx;
    private final SettingsHost host;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final ExecutorService io = GeneralSettingsHelper.daemonIo();
    private final AtomicInteger localUiGen = new AtomicInteger(0);
    private final ScrollView scrollView;
    private final PageShellKit.PageWrap pageWrap;
    private final GeneralSettingsCards v;
    private NativeTheme theme;
    private Bitmap curAvatarBmp, pendingAvatarBmp;
    private final AtomicReference<Bitmap> inflightAvatarBmp = new AtomicReference<>();
    private String lastAvatarDataUrl;
    private FormControlsKit.GoldenDialog activeDialog;
    private SettingsGeneralModels.ProfileData curProfile = SettingsGeneralModels.ProfileData.EMPTY;
    private List<SettingsDeviceModels.UserFontItem> userFonts = List.of();
    private SettingsGeneralModels.MsgActsConfig curMsgActs = SettingsGeneralModels.MsgActsConfig.DEFAULT;
    private volatile int enterGen;
    private boolean syncingProfileInput, panePaused;
    private volatile boolean destroyed;

    public GeneralSettingsPane(Context ctx, NativeTheme theme, SettingsHost host) {
        super(ctx);
        Context app = ctx.getApplicationContext();
        this.appCtx = app != null ? app : ctx;
        this.theme = theme;
        this.host = host;
        scrollView = new ScrollView(ctx);
        scrollView.setOverScrollMode(OVER_SCROLL_NEVER);
        scrollView.setClipToPadding(false);
        pageWrap = new PageShellKit.PageWrap(ctx, theme, SkinPageMetrics.PAGE_MAX_W_NARROW_DP);
        v = new GeneralSettingsCards(ctx, appCtx, theme, host, pageWrap.content(), new GeneralSettingsCards.Actions() {
            @Override public void openLanguagePicker() { GeneralSettingsPane.this.openLanguagePicker(); }
            @Override public void startAvatarPick() { GeneralSettingsPane.this.startAvatarPick(); }
            @Override public void onProfileNameFocusLost() { if (!syncingProfileInput) commitNickname(); }
            @Override public void commitNickname() { GeneralSettingsPane.this.commitNickname(); }
            @Override public void resetProfile() { GeneralSettingsPane.this.resetProfile(); }
            @Override public void saveWebTheme(ThemePrefs next) { GeneralSettingsPane.this.saveWebTheme(next); }
            @Override public void openAccentPicker() { GeneralSettingsPane.this.openAccentPicker(); }
            @Override public void applyAccentHex(String key) { GeneralSettingsPane.this.applyAccentHex(key); }
            @Override public void openFontPicker(String slot) { GeneralSettingsPane.this.openFontPicker(slot); }
            @Override public void applyFontSlot(String slot, String val) { GeneralSettingsPane.this.applyFontSlot(slot, val); }
            @Override public void startFontImport(String slotKey) { GeneralSettingsPane.this.startFontImport(slotKey); }
            @Override public void commitMsgActs(SettingsGeneralModels.MsgActsConfig next) { GeneralSettingsPane.this.commitMsgActs(next); }
            @Override public void commitTopbar(SettingsGeneralModels.TopbarConfig next) { GeneralSettingsPane.this.commitTopbar(next); }
            @Override public void openEnterKeyPicker() { GeneralSettingsPane.this.openEnterKeyPicker(); }
        });
        scrollView.addView(pageWrap, new ViewGroup.LayoutParams(MP, WC));
        addView(scrollView, new LayoutParams(MP, MP));
        v.syncLabels();
        syncFromPrefs();
        applyTheme(theme);
    }

    @Override public String catId() { return CAT_ID; }
    @Override public View asView() { return this; }
    @Override public void onPause() { panePaused = true; }

    @Override
    public void onResume(int visitToken) {
        if (destroyed) return;
        panePaused = false;
        syncFromPrefs();
        Bitmap b = pendingAvatarBmp;
        pendingAvatarBmp = null;
        if (b != null && !b.isRecycled()) openAvatarCropper(b);
    }

    @Override
    public void onLeave() {
        enterGen++;
        panePaused = false;
        clearPendingAvatar();
        if (!destroyed && !syncingProfileInput) commitNickname();
        dismissActiveDialog();
    }

    @Override
    public boolean onBackPressed() {
        if (activeDialog != null && activeDialog.isShowing()) { dismissActiveDialog(); return true; }
        return false;
    }

    @Override
    public void onEnter(int visitToken, boolean triggerAction, boolean focusTarget) {
        if (destroyed) return;
        enterGen++;
        panePaused = false;
        clearPendingAvatar();
        syncFromPrefs();
        refreshRemoteAsync(visitToken);
        if (focusTarget) {
            post(() -> {
                if (destroyed || v.profileBlock == null || v.profileNameEdit == null) return;
                int y = Math.max(0, v.profileBlock.getTop() - theme.dp(12));
                if (UiMotion.enabled()) scrollView.smoothScrollTo(0, y); else scrollView.scrollTo(0, y);
                v.profileNameEdit.requestFocus();
                v.profileNameEdit.setSelection(v.profileNameEdit.getText() == null ? 0 : v.profileNameEdit.getText().length());
            });
        }
    }

    @Override
    public void applyTheme(NativeTheme nextTheme) {
        if (nextTheme == null || destroyed) return;
        theme = nextTheme;
        setBackgroundColor(SkinPageMetrics.pageBgColor(theme.tokens, theme.dark));
        pageWrap.applyTheme(theme);
        v.applyTheme(theme);
        renderAccentSwatches();
        renderMsgActsAndFonts();
    }

    @Override
    public void onLanguageChanged() {
        if (destroyed) return;
        v.syncLabels();
        v.topbarWidget.refreshLanguage();
        syncFromPrefs();
        renderAccentSwatches();
        renderMsgActsAndFonts();
    }

    @Override
    public void destroy() {
        destroyed = true;
        enterGen++;
        panePaused = false;
        clearPendingAvatar();
        dismissActiveDialog();
        mainHandler.removeCallbacksAndMessages(null);
        io.shutdownNow();
        lastAvatarDataUrl = null;
        swapAvatarBitmap(null);
    }

    private void syncFromPrefs() {
        SettingsGeneralModels.LangOption lo = SettingsGeneralModels.findLanguage(
            SettingsGeneralModels.normalizeLangPref(UiPrefsStore.getString(appCtx, "ccapp.lang", "auto")));
        v.langBtn.setText(lo == null ? NativeTheme.t("跟随系统") : lo.nativeName());
        curProfile = SettingsGeneralModels.ProfileData.parse(UiPrefsStore.getString(appCtx, "cc.profile", ""));
        syncingProfileInput = true;
        if (!v.profileNameEdit.hasFocus()) v.profileNameEdit.setText(curProfile.name());
        syncingProfileInput = false;
        renderProfileAvatar();
        ThemePrefs tp = ThemePrefs.read(appCtx);
        v.skinSeg.setSelected(tp.skin); v.modeSeg.setSelected(tp.mode); syncFontBars(tp); v.fsSeg.setSelected(tp.fs);
        v.syncToneFromPrefs();
        Map<String, Object> uiMap = UiPrefsCodec.parseUiMap(UiPrefsStore.getUiJson(appCtx));
        curMsgActs = SettingsGeneralModels.MsgActsConfig.parse(uiMap.get("msgActs"));
        v.topbarWidget.setConfig(SettingsGeneralModels.TopbarConfig.parse(uiMap.get("topbar")));
        v.motionSeg.setSelected(UiPrefsCodec.normalizeMotionMode(UiPrefsStore.getString(appCtx, "cc.motion", "auto")));
        v.foldSeg.setSelected("0".equals(UiPrefsStore.getString(appCtx, "cc_lay_fold", "1")) ? "0" : "1");
        v.enterBtn.setText(GeneralSettingsHelper.enterKeyLabel(UiPrefsStore.getString(appCtx, "cc.enterKey", "send")));
        v.syncCodexPrefs();
        renderAccentSwatches();
        renderMsgActsAndFonts();
    }

    private void refreshRemoteAsync(int visit) {
        final int uiSnap = localUiGen.get();
        runIo(() -> {
            SettingsCoreClient.GeneralPaneBundle b = SettingsCoreClient.fetchGeneralPaneBundle(appCtx);
            SettingsCoreClient.FontsResult fr = b.fonts();
            SettingsCoreClient.UiPrefsResult ur = b.uiPrefs();
            mainHandler.post(() -> {
                if (destroyed || !host.isCatVisible(CAT_ID, visit)) return;
                boolean themeChanged = false;
                if (fr.ok() && fr.data() != null) {
                    userFonts = fr.data().items();
                    themeChanged |= GeneralSettingsHelper.reconcileMissingFonts(appCtx, userFonts);
                }
                if (ur.ok() && ur.prefs() != null && localUiGen.get() == uiSnap) {
                    themeChanged |= GeneralSettingsHelper.reconcileRemoteUiPrefs(appCtx, ur.prefs(), host);
                    syncFromPrefs();
                } else if (fr.ok() && fr.data() != null) {
                    syncFontBars(ThemePrefs.read(appCtx));
                    renderMsgActsAndFonts();
                }
                if (themeChanged) host.onThemePreferenceChanged();
            });
        });
    }

    private void renderAccentSwatches() { GeneralSettingsHelper.renderAccentSwatches(appCtx, theme, v.accentSwatches); }

    private void renderMsgActsAndFonts() {
        GeneralDialogsHelper.renderMsgActsBox(v.msgActsBox, theme, curMsgActs, (isUser, act) -> commitMsgActs(curMsgActs.toggle(isUser, act)));
        GeneralDialogsHelper.renderImportedFontsBox(v.fontsListBox, theme, userFonts, this::confirmDeleteFont);
    }

    private void openLanguagePicker() {
        String cur = SettingsGeneralModels.normalizeLangPref(UiPrefsStore.getString(appCtx, "ccapp.lang", "auto"));
        List<GeneralDialogsHelper.ChoiceItem> items = GeneralSettingsHelper.buildLanguageChoices();
        showTrackedDialog(onDis -> GeneralDialogsHelper.showChoiceDialog(getContext(), theme, NativeTheme.t("语言"), items, cur, code -> {
            String norm = SettingsGeneralModels.normalizeLangPref(code);
            UiPrefsStore.putString(appCtx, "ccapp.lang", norm);
            NativeHostBridge.setLang(norm);
            host.onLanguageChanged(norm);
        }, onDis));
    }

    private void openEnterKeyPicker() {
        String cur = "newline".equals(UiPrefsStore.getString(appCtx, "cc.enterKey", "send")) ? "newline" : "send";
        List<GeneralDialogsHelper.ChoiceItem> items = GeneralSettingsHelper.buildEnterKeyChoices();
        showTrackedDialog(onDis -> GeneralDialogsHelper.showChoiceDialog(getContext(), theme, NativeTheme.t("回车键"), items, cur, val -> {
            String norm = "newline".equals(val) ? "newline" : "send";
            UiPrefsStore.putString(appCtx, "cc.enterKey", norm);
            v.enterBtn.setText(GeneralSettingsHelper.enterKeyLabel(norm));
        }, onDis));
    }

    private void saveWebTheme(ThemePrefs next) { UiPrefsStore.putString(appCtx, "ccapp.theme", next.encodeWebThemePref()); host.onThemePreferenceChanged(); }

    private void openAccentPicker() {
        showTrackedDialog(onDis -> GeneralDialogsHelper.showAccentPicker(
            getContext(), theme, GeneralSettingsHelper.readRawAccentSeed(appCtx), this::applyAccentHex, onDis));
    }

    private void applyAccentHex(String rawHex) {
        String norm = SettingsGeneralModels.normalizeHex6(rawHex);
        ThemePrefs.saveAccent(appCtx, norm);
        persistUiPatch("accent", norm.isEmpty() ? null : norm);
        host.onThemePreferenceChanged();
        renderAccentSwatches();
    }

    private void openFontPicker(String slot) {
        ThemePrefs tp = ThemePrefs.read(appCtx);
        GeneralDialogsHelper.FontPickerCallback cb = new GeneralDialogsHelper.FontPickerCallback() {
            @Override public void onSelect(String prefVal) { applyFontSlot(slot, prefVal); }
            @Override public void onRequestImport(String slotKey) { startFontImport(slotKey); }
            @Override public void onRequestDelete(SettingsDeviceModels.UserFontItem item) { confirmDeleteFont(item); }
        };
        showTrackedDialog(onDis -> GeneralDialogsHelper.showFontPicker(
            getContext(), theme, slot, "uifont".equals(slot) ? tp.uifont : tp.readfont, userFonts, cb,
            d -> { onDis.accept(d); if (!destroyed) syncFontBars(ThemePrefs.read(appCtx)); }
        ));
    }

    private void applyFontSlot(String slot, String prefVal) {
        GeneralSettingsHelper.saveFontSlot(appCtx, slot, prefVal);
        syncFontBars(ThemePrefs.read(appCtx));
        host.onThemePreferenceChanged();
    }

    private void startFontImport(String slotKey) {
        final int eGen = enterGen;
        host.pickFiles("*/*", false, uris -> {
            if (destroyed || eGen != enterGen || uris == null || uris.length == 0 || uris[0] == null) return;
            Uri uri = uris[0];
            runIo(() -> {
                String name = NativeHostBridge.readContentDisplayName(appCtx, uri);
                mainHandler.post(() -> { if (!destroyed && eGen == enterGen) host.toast(NativeTheme.f("正在导入 {0}…", name)); });
                SettingsCoreClient.FontUploadResult up = SettingsCoreClient.uploadFont(appCtx, uri, name, GeneralDialogsHelper.FONT_CACHE_SINK);
                SettingsCoreClient.FontsResult list = up.ok() ? SettingsCoreClient.fetchFonts(appCtx) : null;
                mainHandler.post(() -> {
                    if (destroyed) return;
                    if (!up.ok() || up.font() == null) { host.toast(NativeTheme.f("导入失败：{0}", up.error())); return; }
                    boolean same = eGen == enterGen;
                    if (same && list != null && list.ok() && list.data() != null) userFonts = list.data().items();
                    if (!slotKey.isEmpty()) applyFontSlot(slotKey, "u:" + up.font().id());
                    host.toast(up.duplicate() ? NativeTheme.f("这个字体已经导入过了：{0}", up.font().name()) : NativeTheme.f("已导入 {0}", up.font().name()));
                    if (same) { syncFontBars(ThemePrefs.read(appCtx)); renderMsgActsAndFonts(); }
                });
            });
        });
    }

    private void confirmDeleteFont(SettingsDeviceModels.UserFontItem item) {
        String msg = GeneralSettingsHelper.deleteFontConfirmMessage(ThemePrefs.read(appCtx), item);
        showTrackedDialog(onDis -> GeneralDialogsHelper.showConfirmDialog(
            getContext(), theme, UiCopy.delete(), msg, UiCopy.delete(), true, () -> performDeleteFont(item), onDis));
    }

    private void performDeleteFont(SettingsDeviceModels.UserFontItem item) {
        final int eGen = enterGen;
        runIo(() -> {
            SettingsCoreClient.OpResult del = SettingsCoreClient.deleteFont(appCtx, item.id(), GeneralDialogsHelper.FONT_CACHE_SINK);
            SettingsCoreClient.FontsResult list = del.ok() ? SettingsCoreClient.fetchFonts(appCtx) : null;
            mainHandler.post(() -> {
                if (destroyed) return;
                if (!del.ok()) { host.toast(UiCopy.deleteFailed(del.message())); return; }
                boolean same = eGen == enterGen;
                if (same && list != null && list.ok() && list.data() != null) userFonts = list.data().items();
                String pref = "u:" + item.id();
                ThemePrefs tp = ThemePrefs.read(appCtx);
                boolean reset = false;
                if (pref.equals(tp.uifont)) { GeneralSettingsHelper.saveFontSlot(appCtx, "uifont", "cc"); reset = true; }
                if (pref.equals(tp.readfont)) { GeneralSettingsHelper.saveFontSlot(appCtx, "readfont", "serif"); reset = true; }
                if (reset) host.onThemePreferenceChanged();
                host.toast(NativeTheme.t("已删除"));
                if (same) { syncFontBars(ThemePrefs.read(appCtx)); renderMsgActsAndFonts(); }
            });
        });
    }

    private void startAvatarPick() {
        final int eGen = enterGen;
        host.pickFiles("image/*", false, uris -> {
            if (destroyed || eGen != enterGen || uris == null || uris.length == 0 || uris[0] == null) return;
            Uri uri = uris[0];
            runIo(() -> {
                Bitmap bmp = GeneralDialogsHelper.decodeAvatarBitmapSafely(appCtx, uri);
                if (bmp == null) {
                    mainHandler.post(() -> { if (!destroyed && eGen == enterGen) host.toast(NativeTheme.t("读不了这张图片")); });
                    return;
                }
                final Bitmap posted = bmp;
                GeneralSettingsHelper.recycleSafe(inflightAvatarBmp.getAndSet(posted));
                if (destroyed || eGen != enterGen) {
                    if (inflightAvatarBmp.compareAndSet(posted, null)) GeneralSettingsHelper.recycleSafe(posted);
                    return;
                }
                if (!mainHandler.post(() -> {
                    if (!inflightAvatarBmp.compareAndSet(posted, null)) return;
                    if (destroyed || eGen != enterGen) { GeneralSettingsHelper.recycleSafe(posted); return; }
                    if (panePaused) { clearPendingAvatar(); pendingAvatarBmp = posted; } else openAvatarCropper(posted);
                })) {
                    if (inflightAvatarBmp.compareAndSet(posted, null)) GeneralSettingsHelper.recycleSafe(posted);
                }
            });
        });
    }

    private void openAvatarCropper(Bitmap bmp) {
        showTrackedDialog(onDis -> GeneralDialogsHelper.showAvatarCropper(
            getContext(), theme, bmp, dataUrl -> saveProfile(curProfile.name(), dataUrl), onDis));
    }

    private void clearPendingAvatar() {
        GeneralSettingsHelper.recycleSafe(inflightAvatarBmp.getAndSet(null));
        Bitmap b = pendingAvatarBmp; pendingAvatarBmp = null; GeneralSettingsHelper.recycleSafe(b);
    }

    private void commitNickname() {
        String clean = SettingsGeneralModels.sanitizeProfileName(v.profileNameEdit.getText() == null ? "" : v.profileNameEdit.getText().toString());
        if (!clean.equals(curProfile.name())) saveProfile(clean, curProfile.avatarDataUrl());
    }

    private void resetProfile() {
        curProfile = SettingsGeneralModels.ProfileData.EMPTY;
        syncingProfileInput = true; v.profileNameEdit.setText(""); syncingProfileInput = false;
        UiPrefsStore.remove(appCtx, "cc.profile");
        host.onProfileChanged("{}");
        renderProfileAvatar();
    }

    private void saveProfile(String name, String avDataUrl) {
        curProfile = new SettingsGeneralModels.ProfileData(name, avDataUrl);
        String json = curProfile.toJson();
        if (curProfile.isEmpty()) UiPrefsStore.remove(appCtx, "cc.profile"); else UiPrefsStore.putString(appCtx, "cc.profile", json);
        host.onProfileChanged(json);
        renderProfileAvatar();
    }

    private void commitMsgActs(SettingsGeneralModels.MsgActsConfig next) {
        if (next != null) { curMsgActs = next; persistUiPatch("msgActs", next.toUiPatchValue()); renderMsgActsAndFonts(); }
    }

    private void commitTopbar(SettingsGeneralModels.TopbarConfig next) {
        if (next != null) { v.topbarWidget.setConfig(next); persistUiPatch("topbar", next.toUiPatchValue()); }
    }

    private void persistUiPatch(String key, Object val) {
        localUiGen.incrementAndGet();
        UiPrefsStore.updateUiField(appCtx, key, val);
        host.onUiPrefChanged(key, val);
        Map<String, Object> p = new LinkedHashMap<>();
        p.put(key, val);
        runIo(() -> SettingsCoreClient.saveUiPrefs(appCtx, p));
    }

    private void renderProfileAvatar() {
        v.avatarInitialTv.setText(curProfile.initial("", NativeHostBridge.appLabel()));
        String url = curProfile.avatarDataUrl();
        if (url.equals(lastAvatarDataUrl)) return;
        lastAvatarDataUrl = url;
        if (url.isEmpty()) { swapAvatarBitmap(null); return; }
        runIo(() -> {
            Bitmap decoded = GeneralDialogsHelper.decodeAvatarDataUrl(url);
            mainHandler.post(() -> {
                if (destroyed || !url.equals(lastAvatarDataUrl)) { GeneralSettingsHelper.recycleSafe(decoded); return; }
                swapAvatarBitmap(decoded);
            });
        });
    }

    private void swapAvatarBitmap(Bitmap next) {
        Bitmap old = curAvatarBmp; curAvatarBmp = next;
        if (next != null) { v.avatarIv.setImageBitmap(next); v.avatarIv.setVisibility(VISIBLE); v.avatarInitialTv.setVisibility(GONE); }
        else { v.avatarIv.setImageDrawable(null); v.avatarIv.setVisibility(GONE); v.avatarInitialTv.setVisibility(VISIBLE); }
        if (old != next) GeneralSettingsHelper.recycleSafe(old);
    }

    private void syncFontBars(ThemePrefs tp) {
        GeneralSettingsHelper.syncFontSlotBar("uifont", v.uiFontSeg, tp.uifont, userFonts);
        GeneralSettingsHelper.syncFontSlotBar("readfont", v.readFontSeg, tp.readfont, userFonts);
    }

    private void showTrackedDialog(Function<Consumer<FormControlsKit.GoldenDialog>, FormControlsKit.GoldenDialog> factory) {
        dismissActiveDialog();
        FormControlsKit.GoldenDialog dlg = factory.apply(this::clearActiveDialog);
        if (dlg != null) activeDialog = dlg;
    }

    private void clearActiveDialog(FormControlsKit.GoldenDialog dlg) { if (activeDialog == dlg) activeDialog = null; }
    private void dismissActiveDialog() { FormControlsKit.GoldenDialog d = activeDialog; activeDialog = null; GeneralSettingsHelper.dismissDialogQuietly(d); }
    private void runIo(Runnable t) { if (!destroyed) { try { io.execute(t); } catch (RejectedExecutionException ignored) { /* 销毁阶段忽略异步任务 */ } } }
}
